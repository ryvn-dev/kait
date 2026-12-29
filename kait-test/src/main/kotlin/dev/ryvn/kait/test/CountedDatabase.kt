@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Where a [CountedDatabase] tells of commits. */
internal interface CommitWatch {
    /** Commits with [carryOut] what adds rows with [keys], and counts them; or stops or fails before or after it. */
    fun commit(keys: List<String>, carryOut: () -> Unit)

    /** Makes any commit with [carryOut], which returns the keys of the rows it added, and counts them; or stops before or after it. */
    fun stopPoint(carryOut: () -> List<String>)
}

/**
 * What the database of a stopped process says to the code that still uses it. It is an SQLException, as of a lost connection,
 * so that a pool and a transaction manager clean up after it: an error passes many of them by, and the transaction that it
 * leaves open on the thread is what the next process would then trip on.
 */
internal class StoppedDatabase(stop: ProcessStopped) : SQLException(stop.message, "08006", stop)

/** The keys that the query [rows] returns, of which those that were there at first or were counted are not new. */
internal class CountedRows(private val rows: String, source: DataSource) {
    private val lock = Any()
    private var known: List<String> = source.connection.use(::keysOn)

    /** The keys that are new on [connection]; null when its transaction is of no use any more, which its commit says. */
    fun newOn(connection: Connection): List<String>? {
        val now = try {
            keysOn(connection)
        } catch (_: SQLException) {
            return null
        }
        return synchronized(lock) { now.toMutableList().apply { known.forEach(::remove) } }
    }

    fun count(keys: List<String>): Unit = synchronized(lock) { known = known + keys }

    private fun keysOn(connection: Connection): List<String> = connection.createStatement().use { statement ->
        statement.executeQuery(rows).use { row -> buildList { while (row.next()) add(row.getString(1).orEmpty()) } }
    }
}

/**
 * [source] with its commits told to [watch]: each one when [every], otherwise those that add to [counted]. A statement in
 * auto-commit mode is a commit of its own, and so is a batch.
 *
 * What [process] opened through it ends when that process stops: it is rolled back and closed at once, and from then on each
 * statement, commit and new connection throws [StoppedDatabase]. So nothing the stopped code still does reaches a connection
 * that a pool has handed to the next process.
 */
internal class CountedDatabase(
    private val source: DataSource,
    private val counted: CountedRows?,
    private val watch: CommitWatch,
    private val process: ProcessLife?,
    private val every: Boolean,
) {
    private val open = ConcurrentHashMap.newKeySet<Session>()
    private val refusals = AtomicInteger()

    init {
        process?.whenStopped { open.forEach { it.end() } }
    }

    fun dataSource(): DataSource = proxy(DataSource::class.java) { method, args ->
        if (method.name == "getConnection") {
            process?.checkAlive()
            Session(method.on(source, args) as Connection).also { if (process?.stopped == true) it.end() }.self
        } else {
            method.on(source, args)
        }
    }

    private enum class State { Open, Closed, Ended }

    private inner class Session(private val connection: Connection) {
        private val autoCommitAtFirst = connection.autoCommit

        @Volatile
        private var state = State.Open

        /** Whether a statement ran in the transaction that is open now. */
        private var used = false

        /** Whether a statement such as BEGIN opened a transaction, which the driver calls auto-commit mode all the same. */
        private var begunInSql = false

        val self: Connection = proxy(Connection::class.java, ::call)

        init {
            open += this
        }

        fun end() {
            if (state != State.Open) return
            state = State.Ended
            open -= this
            quietly {
                if (begunInSql) connection.createStatement().use { it.execute("ROLLBACK") }
                if (!connection.autoCommit) connection.rollback()
                connection.autoCommit = autoCommitAtFirst
            }
            quietly { connection.close() }
        }

        private fun quietly(cleanUp: () -> Unit) = try {
            cleanUp()
        } catch (_: SQLException) {
            // The database rolls back what a lost connection had open.
        }

        private fun call(method: Method, args: Array<out Any?>?): Any? = when {
            state != State.Open -> whenOver(method)
            else -> when (method.name) {
                "commit" -> commit()
                "rollback" -> {
                    if (args.isNullOrEmpty()) used = false
                    method.on(connection, args)
                }
                "setAutoCommit" -> {
                    // Turning it on commits what is open.
                    if (args!![0] == true && !connection.autoCommit && used) commit()
                    method.on(connection, args)
                }
                "close" -> {
                    state = State.Closed
                    open -= this
                    method.on(connection, args)
                }
                "prepareStatement", "prepareCall" ->
                    statement(method.on(connection, args) as PreparedStatement, method.returnType, args!![0] as String)
                "createStatement" -> statement(method.on(connection, args) as Statement, Statement::class.java, null)
                else -> method.on(connection, args)
            }
        }

        /** What a call on a connection or statement does that was closed, or whose process stopped. */
        private fun whenOver(method: Method): Any? = when (method.name) {
            "close", "rollback", "abort" -> null
            "isClosed" -> true
            "isValid" -> false
            else -> {
                if (state == State.Ended) process?.checkAlive()
                throw SQLException("This connection is closed.", "08003")
            }
        }

        private fun statement(statement: Statement, type: Class<*>, prepared: String?): Any = proxy(type) { method, args ->
            when {
                method.name == "getConnection" -> self
                state != State.Open -> whenOver(method)
                !method.name.startsWith("execute") -> method.on(statement, args)
                else -> execute(prepared ?: args?.firstOrNull() as? String, method.name) { method.on(statement, args) }
            }
        }

        private fun execute(sql: String?, call: String, run: () -> Any?): Any? {
            process?.checkAlive()
            if (!connection.autoCommit) {
                used = true
                return run()
            }
            if (!every) return if (call == "executeQuery") run() else alone(run)
            val word = sql?.let { firstWord.find(it)?.groupValues?.get(1)?.uppercase() }.orEmpty()
            return when {
                sql != null && begin.matches(sql) -> run().also { begunInSql = true }
                begunInSql && word == "ROLLBACK" && !toSavepoint.containsMatchIn(sql.orEmpty()) -> run().also { begunInSql = false }
                begunInSql && word !in commits -> run()
                (call == "execute" || call == "executeQuery") && (word in reads || word == "WITH" && !changes.containsMatchIn(sql.orEmpty())) -> run()
                else -> {
                    var result: Any? = null
                    watch.stopPoint {
                        result = run()
                        begunInSql = false
                        counted?.newOn(connection).orEmpty().also { counted?.count(it) }
                    }
                    result
                }
            }
        }

        /** Runs one statement of a connection in auto-commit mode so that its commit is seen before it is made. */
        private fun alone(statement: () -> Any?): Any? {
            connection.autoCommit = false
            var done = false
            try {
                return statement().also {
                    commit()
                    done = true
                }
            } finally {
                if (state == State.Open) {
                    if (!done) connection.rollback()
                    connection.autoCommit = true
                }
            }
        }

        private fun commit() {
            process?.checkAlive()
            if (every) {
                return watch.stopPoint {
                    val new = counted?.newOn(connection).orEmpty()
                    committed(new)
                    new
                }
            }
            val new = counted?.newOn(connection).orEmpty()
            if (new.isEmpty()) committed(new) else watch.commit(new) { committed(new) }
        }

        private fun committed(new: List<String>) {
            connection.commit()
            used = false
            counted?.count(new)
        }
    }

    private fun Method.on(target: Any, args: Array<out Any?>?): Any? = try {
        invoke(target, *args.orEmpty())
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    }

    /** Runs [call] of [method], and says that the process stopped as the driver would say that the connection is lost. */
    private fun asDriver(method: Method, call: () -> Any?): Any? = try {
        call()
    } catch (stop: ProcessStopped) {
        // A loop that tries again until the database is back is not ended by an exception of the database.
        if (refusals.incrementAndGet() > REFUSALS || method.exceptionTypes.none { it.isAssignableFrom(SQLException::class.java) }) throw stop
        throw StoppedDatabase(stop)
    }

    private fun <T> proxy(type: Class<T>, handle: (Method, Array<out Any?>?) -> Any?): T =
        type.cast(
            Proxy.newProxyInstance(CountedDatabase::class.java.classLoader, arrayOf(type)) { self, method, args ->
                when {
                    method.declaringClass != Any::class.java -> asDriver(method) { handle(method, args) }
                    method.name == "equals" -> self === args[0]
                    method.name == "hashCode" -> System.identityHashCode(self)
                    else -> "${type.simpleName} watched by kait-test"
                }
            },
        )

    private companion object {
        const val REFUSALS = 1000
        val firstWord = Regex("^(?:\\s|--[^\\n]*\\n|/\\*.*?\\*/|\\()*([A-Za-z]+)", RegexOption.DOT_MATCHES_ALL)
        val begin = Regex("\\s*(BEGIN|START\\s+TRANSACTION)[A-Za-z ,]*;?\\s*", RegexOption.IGNORE_CASE)
        val commits = setOf("COMMIT", "END")
        val reads = setOf("SELECT", "VALUES", "TABLE", "SHOW", "EXPLAIN", "DESCRIBE", "PRAGMA", "SET", "RESET", "USE", "ROLLBACK")
        val changes = Regex("\\b(insert|update|delete|merge)\\b", RegexOption.IGNORE_CASE)
        val toSavepoint = Regex("\\bto\\b", RegexOption.IGNORE_CASE)
    }
}
