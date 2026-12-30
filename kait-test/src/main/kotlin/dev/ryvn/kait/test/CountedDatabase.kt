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

    /**
     * Makes any commit with [carryOut], which returns the keys of the rows it added, and counts them; or stops before or after
     * it, or throws a [brokenConnection] in place of either. [work] is what is committed, complete once [carryOut] has run, and
     * [database] the name that the test gave the database.
     */
    fun stopPoint(work: SqlWork, database: String?, carryOut: () -> List<String>)

    /** The database refused [sql] with [error], and the application goes on from there. */
    fun refused(sql: String?, error: SQLException) {}

    /** The application opened a connection to [database]; what this returns tells its set-up from its work. Null when all is work. */
    fun opened(database: Any): OpenedConnections.Opened? = null

    /** [work] is committed as the set-up of a connection, and is no commit to stop at. */
    fun setsUp(work: SqlWork) {}
}

/**
 * What the database of a stopped process says to the code that still uses it. It is an SQLException, as of a lost connection,
 * so that a pool and a transaction manager clean up after it: an error passes many of them by, and the transaction that it
 * leaves open on the thread is what the next process would then trip on.
 */
internal class StoppedDatabase(stop: ProcessStopped) : SQLException(stop.message, "08006", stop)

internal const val CONNECTION_BROKE = "The connection to the database broke during the commit."
internal const val CONNECTION_CLOSED = "This connection is closed."

/**
 * What the driver says when the connection breaks during a commit. It says the same whether the database carried the commit out
 * or never got it, as the driver of PostgreSQL does, so no code can tell the two apart by it.
 */
internal fun brokenConnection() = SQLException(CONNECTION_BROKE, "08006")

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
 *
 * A connection that [watch] breaks at a commit ends too, and only that one: a new connection works.
 *
 * What each connection defines first, as [OpenedConnections] sees it, is carried out and is no commit to stop at.
 */
internal class CountedDatabase(
    private val source: DataSource,
    private val counted: CountedRows?,
    private val watch: CommitWatch,
    private val process: ProcessLife?,
    private val every: Boolean,
    private val name: String? = null,
) {
    private val open = ConcurrentHashMap.newKeySet<Session>()
    private val refusals = AtomicInteger()

    /** What tells this database from another one, also in the next process. */
    private val database: Any = (source as? DriverSource)?.id ?: source

    init {
        process?.whenStopped { open.forEach { it.end(State.Ended) } }
    }

    fun dataSource(): DataSource = proxy(DataSource::class.java) { method, args ->
        if (method.name == "getConnection") {
            process?.checkAlive()
            Session(method.on(source, args) as Connection).also { if (process?.stopped == true) it.end(State.Ended) }.self
        } else {
            method.on(source, args)
        }
    }

    private enum class State { Open, Closed, Ended, Broken }

    private inner class Session(private val connection: Connection) {
        private val autoCommitAtFirst = connection.autoCommit

        @Volatile
        private var state = State.Open

        /** Whether a statement ran in the transaction that is open now. */
        private var used = false

        /** Whether a statement such as BEGIN opened a transaction, which the driver calls auto-commit mode all the same. */
        private var begunInSql = false

        /** What the statements did since the last commit. */
        private var work = SqlWork()

        /** Tells of the rows that the last statement touched: after `execute` a client asks for their number in a call of its own. */
        private var countLast: (Any?) -> Unit = {}

        /** Whether the last statement was a batch, of which a part may have run when the database refuses it. */
        private var batch = false

        private val opened = if (every) watch.opened(database) else null

        val self: Connection = proxy(Connection::class.java, ::call)

        init {
            open += this
        }

        /** Rolls back what is open, gives the connection back, and lets nothing through from here on. */
        fun end(how: State) {
            if (state != State.Open) return
            state = how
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
                    if (args.isNullOrEmpty()) {
                        used = false
                        work = SqlWork()
                    }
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

        /** What a call on a connection or statement does that was closed, or that broke, or whose process stopped. */
        private fun whenOver(method: Method): Any? = when {
            method.name == "close" || method.name == "abort" || method.name == "rollback" && state != State.Broken -> null
            method.name == "isClosed" -> true
            method.name == "isValid" -> false
            else -> {
                if (state == State.Ended) process?.checkAlive()
                throw SQLException(CONNECTION_CLOSED, "08003")
            }
        }

        /**
         * Makes a commit of [work] with [carryOut] where the process can stop and the connection can break, unless the test prepares or
         * the connection sets itself up.
         */
        private fun stopPoint(work: SqlWork, carryOut: () -> List<String>) {
            val setsUp = opened?.setsUpWith(work) == true
            val carriedOut = { carryOut().also { opened?.begunWith(work) } }
            if (process?.prepares == true) {
                carriedOut()
                return
            }
            if (setsUp) {
                watch.setsUp(work)
                answered(work.definition) { carriedOut() }
                return
            }
            try {
                watch.stopPoint(work, name, carriedOut)
            } catch (stop: ProcessStopped) {
                opened?.begunWith(work, cut = true)
                throw stop
            } catch (failed: SQLException) {
                if (failed.message == CONNECTION_BROKE) {
                    opened?.begunWith(work, cut = true)
                    end(State.Broken)
                }
                throw failed
            }
        }

        private fun statement(statement: Statement, type: Class<*>, prepared: String?): Any {
            val batched = LinkedHashSet<String>()
            var count: (Any?) -> Unit = {}
            return proxy(type) { method, args ->
                val given = args?.firstOrNull() as? String
                when {
                    method.name == "getConnection" -> self
                    state != State.Open -> whenOver(method)
                    method.name.startsWith("execute") -> {
                        val sql = prepared ?: given ?: batched.joinToString(";\n").ifEmpty { null }
                        batched.clear()
                        execute(sql, method.name) { method.on(statement, args) }.also { count = countLast }
                    }
                    method.name == "getUpdateCount" || method.name == "getLargeUpdateCount" -> method.on(statement, args).also {
                        count(it)
                        count = {}
                    }
                    else -> {
                        if (method.name == "addBatch" && given != null) batched += given
                        method.on(statement, args)
                    }
                }
            }
        }

        /** Runs the statement [sql], which commits nothing, with [run], and tells of a refusal. */
        private fun answered(sql: String?, run: () -> Any?): Any? = try {
            run()
        } catch (refused: SQLException) {
            if (every && process?.stopped != true) watch.refused(sql, refused)
            throw refused
        }

        /** [answered] in the transaction that is open. */
        private fun within(sql: String?, run: () -> Any?): Any? = noted(work, sql) {
            work.runs(sql)
            answered(sql, run)
        }

        /** Runs the statement [sql], of which [making] was told, with [run], and tells [making] what became of it. */
        private fun noted(making: SqlWork, sql: String?, run: () -> Any?): Any? = try {
            run().also {
                making.ended(sql, it)
                countLast = if (it is Boolean) { rows -> making.ended(sql, rows) } else { _ -> }
            }
        } catch (refused: SQLException) {
            if (!batch) making.refused(sql)
            throw refused
        }

        private fun execute(sql: String?, call: String, run: () -> Any?): Any? {
            process?.checkAlive()
            opened?.runs()
            countLast = {}
            batch = call.endsWith("Batch")
            if (!connection.autoCommit) {
                used = true
                return within(sql, run)
            }
            if (!every) return if (call == "executeQuery") run() else alone(run)
            val word = sql?.let { firstWord.find(it)?.groupValues?.get(1)?.uppercase() }.orEmpty()
            return when {
                sql != null && begin.matches(sql) -> run().also { begunInSql = true }
                begunInSql && word == "ROLLBACK" && !toSavepoint.containsMatchIn(sql.orEmpty()) -> run().also {
                    begunInSql = false
                    work = SqlWork()
                }
                begunInSql && word !in commits -> within(sql, run)
                (call == "execute" || call == "executeQuery") && (word in reads || word == "WITH" && !changes.containsMatchIn(sql.orEmpty())) -> answered(sql, run)
                else -> {
                    var result: Any? = null
                    val making = if (begunInSql) work else SqlWork().apply { runs(sql) }
                    stopPoint(making) {
                        result = noted(making, sql, run)
                        begunInSql = false
                        work = SqlWork()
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
                return stopPoint(work) {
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
            work = SqlWork()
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
