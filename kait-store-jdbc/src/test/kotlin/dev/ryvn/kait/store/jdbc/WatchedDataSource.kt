package dev.ryvn.kait.store.jdbc

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Statement
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * A data source whose statements, commits and closes pass [before] and [after] with the real connection and the SQL
 * ([COMMIT] or [CLOSE] for those), so a test can pause, cut or fail a store transaction at a chosen point.
 */
internal class WatchedDataSource(private val delegate: DataSource) {
    @Volatile
    var before: (Connection, String) -> Unit = { _, _ -> }

    @Volatile
    var after: (Connection, String) -> Unit = { _, _ -> }

    /** SQL of every statement that ran, in order. */
    val executed: MutableList<String> = Collections.synchronizedList(mutableListOf())

    val dataSource: DataSource = proxy(DataSource::class.java) { method, args ->
        val result = method.invoke(delegate, *args.orEmpty())
        if (method.name == "getConnection") watch(result as Connection) else result
    }

    private fun watch(connection: Connection): Connection = proxy(Connection::class.java) { method, args ->
        when (method.name) {
            "prepareStatement" -> watch(PreparedStatement::class.java, method.invoke(connection, *args.orEmpty()) as PreparedStatement, connection, args!![0] as String)
            "createStatement" -> watch(Statement::class.java, method.invoke(connection, *args.orEmpty()) as Statement, connection, null)
            "commit" -> {
                before(connection, COMMIT)
                method.invoke(connection)
                after(connection, COMMIT)
                null
            }
            "close" -> {
                method.invoke(connection)
                after(connection, CLOSE)
                null
            }
            else -> method.invoke(connection, *args.orEmpty())
        }
    }

    private fun <S : Statement> watch(type: Class<S>, statement: S, connection: Connection, prepared: String?): S =
        proxy(type) { method, args ->
            if (method.name in executions) {
                val sql = prepared ?: args!![0] as String
                before(connection, sql)
                val result = method.invoke(statement, *args.orEmpty())
                executed += sql
                after(connection, sql)
                result
            } else {
                method.invoke(statement, *args.orEmpty())
            }
        }

    companion object {
        const val COMMIT: String = "COMMIT"
        const val CLOSE: String = "CLOSE"
        private val executions = setOf("execute", "executeQuery", "executeUpdate", "executeLargeUpdate", "executeBatch")

        private fun <T> proxy(type: Class<T>, handle: (Method, Array<out Any?>?) -> Any?): T =
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
                    try {
                        handle(method, args)
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                },
            )
    }
}

/**
 * Makes the first statement or commit that [matches] accepts after [arm] wait in the database until [letGo], so a test
 * can act on its caller meanwhile; it then runs, or fails with [failure].
 */
internal class HeldStatement(source: DataSource, private val failure: SQLException? = null, private val matches: (String) -> Boolean) {
    private val reached = CountDownLatch(1)
    private val gone = CountDownLatch(1)
    private val matched = AtomicInteger()

    @Volatile
    private var armed = false

    val dataSource: DataSource = WatchedDataSource(source).apply {
        before = { _, sql ->
            if (armed && matches(sql) && matched.getAndIncrement() == 0) {
                reached.countDown()
                check(gone.await(LONGEST_WAIT_SECONDS, TimeUnit.SECONDS)) { "The test never let go of: $sql" }
                failure?.let { throw it }
            }
        }
    }.dataSource

    /** How many statements since [arm] matched, the held one included. */
    val count: Int get() = matched.get()

    fun arm() {
        armed = true
    }

    fun awaitReached() = check(reached.await(LONGEST_WAIT_SECONDS, TimeUnit.SECONDS)) { "No statement to hold was reached." }

    fun letGo() = gone.countDown()

    private companion object {
        const val LONGEST_WAIT_SECONDS = 30L
    }
}
