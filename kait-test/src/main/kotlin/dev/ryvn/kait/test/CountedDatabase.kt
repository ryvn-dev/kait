package dev.ryvn.kait.test

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import javax.sql.DataSource

/** Where a [CountedDatabase] tells of the rows that a commit adds. */
internal interface CommitWatch {
    /** Throws when the process has stopped, so that nothing it still does reaches the database. */
    fun checkAlive()

    /** Commits with [carryOut] what adds rows with [keys], and counts them; or stops or fails before or after it. */
    fun commit(keys: List<String>, carryOut: () -> Unit)
}

/**
 * [source] with every commit told to [watch] that adds keys to what the query [rows] returns. Rolling back and closing always
 * pass, so that a stopped process leaves no transaction open. A statement in auto-commit mode is a transaction of its own.
 */
internal class CountedDatabase(private val source: DataSource, private val rows: String, private val watch: CommitWatch) {
    private val lock = Any()
    private var committed: List<String> = source.connection.use(::keysOn)

    fun dataSource(): DataSource = proxy(DataSource::class.java) { method, args ->
        if (method.name == "getConnection") {
            watch.checkAlive()
            counted(method.on(source, args) as Connection)
        } else {
            method.on(source, args)
        }
    }

    private fun counted(connection: Connection): Connection {
        lateinit var self: Connection
        self = proxy(Connection::class.java) { method, args ->
            when (method.name) {
                "commit" -> commit(connection)
                "setAutoCommit" -> {
                    // Turning it on commits what is open.
                    if (args!![0] == true && !connection.autoCommit) commit(connection)
                    method.on(connection, args)
                }
                "prepareStatement", "prepareCall" -> counted(method.on(connection, args) as PreparedStatement, method.returnType, connection, self)
                "createStatement" -> counted(method.on(connection, args) as Statement, Statement::class.java, connection, self)
                else -> method.on(connection, args)
            }
        }
        return self
    }

    private fun counted(statement: Statement, type: Class<*>, connection: Connection, self: Connection): Any =
        proxy(type) { method, args ->
            when {
                method.name == "getConnection" -> self
                !method.name.startsWith("execute") -> method.on(statement, args)
                method.name == "executeQuery" || !connection.autoCommit -> {
                    watch.checkAlive()
                    method.on(statement, args)
                }
                else -> {
                    watch.checkAlive()
                    alone(connection) { method.on(statement, args) }
                }
            }
        }

    /** Runs one statement of a connection in auto-commit mode so that its commit is seen. */
    private fun alone(connection: Connection, statement: () -> Any?): Any? {
        connection.autoCommit = false
        var done = false
        try {
            return statement().also {
                commit(connection)
                done = true
            }
        } finally {
            if (!done) connection.rollback()
            connection.autoCommit = true
        }
    }

    private fun commit(connection: Connection) {
        watch.checkAlive()
        val now = try {
            keysOn(connection)
        } catch (_: SQLException) {
            // The transaction is of no use any more, which its commit says.
            return connection.commit()
        }
        val new = synchronized(lock) { now.toMutableList().apply { committed.forEach(::remove) } }
        if (new.isEmpty()) return connection.commit()
        watch.commit(new) {
            connection.commit()
            synchronized(lock) { committed = committed + new }
        }
    }

    private fun keysOn(connection: Connection): List<String> = connection.createStatement().use { statement ->
        statement.executeQuery(rows).use { row -> buildList { while (row.next()) add(row.getString(1).orEmpty()) } }
    }

    private fun Method.on(target: Any, args: Array<out Any?>?): Any? = try {
        invoke(target, *args.orEmpty())
    } catch (failure: InvocationTargetException) {
        throw failure.targetException
    }

    private fun <T> proxy(type: Class<T>, handle: (Method, Array<out Any?>?) -> Any?): T =
        type.cast(Proxy.newProxyInstance(CountedDatabase::class.java.classLoader, arrayOf(type)) { _, method, args -> handle(method, args) })
}
