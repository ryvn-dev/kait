package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import java.io.PrintWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.Driver
import java.sql.DriverManager
import java.sql.DriverPropertyInfo
import java.sql.SQLException
import java.sql.SQLFeatureNotSupportedException
import java.util.Properties
import java.util.ServiceLoader
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import javax.sql.DataSource

/**
 * [HostProcess.stopping] for a service whose framework opens its connections from configuration. Name this class as the JDBC driver
 * in the configuration of the test, and leave the URL as it is:
 *
 * ```
 * quarkus.datasource.jdbc.driver=dev.ryvn.kait.test.StoppingDriver
 * quarkus.datasource.jdbc.pooling-enabled=false
 * ```
 *
 * or, on Spring Boot, `spring.datasource.driver-class-name=dev.ryvn.kait.test.StoppingDriver`.
 *
 * While [verifyEffects] or [verifyWrites] runs, each new connection belongs to the process that runs then, as if the block that
 * builds the service had called `stopping(...)`; do not call it as well. What [HostProcess.kept] commits is no point to stop at. At
 * any other time a connection is one of the database's own driver, which is found by the URL on the class path.
 *
 * A framework that is not started again for each process needs its pool off, as above: a connection from before the search is not
 * watched, and the search says so when the service uses one. Two searches at the same time in one JVM are refused.
 *
 * It does not register itself with [DriverManager], so it opens only the connections of a pool that names it. For a service that
 * calls [DriverManager] itself, the test registers it there for as long as it runs, in place of every other driver. One that stays
 * beside it opens connections that the search does not see: [DriverManager] asks its drivers in turn, and goes on to the next when
 * a stopped process is refused.
 */
@ExperimentalKaitApi
public class StoppingDriver : Driver {
    private val drivers = ConcurrentHashMap<String, Driver>()

    override fun acceptsURL(url: String?): Boolean = url != null && url.startsWith("jdbc:")

    override fun connect(url: String?, info: Properties?): Connection? {
        if (url == null || !acceptsURL(url)) return null
        val properties = Properties().apply { info?.let(::putAll) }
        return RunningSearch.connection(DriverSource(drivers.computeIfAbsent(url, ::driverFor), url, properties))
    }

    override fun getPropertyInfo(url: String?, info: Properties?): Array<DriverPropertyInfo> =
        if (url == null || !acceptsURL(url)) emptyArray() else drivers.computeIfAbsent(url, ::driverFor).getPropertyInfo(url, info)

    override fun getMajorVersion(): Int = 1

    override fun getMinorVersion(): Int = 0

    override fun jdbcCompliant(): Boolean = false

    override fun getParentLogger(): Logger = throw SQLFeatureNotSupportedException("StoppingDriver has no logger.")

    /** The driver that takes [url]: a registered one, or one on the class path that nobody has loaded yet. */
    private fun driverFor(url: String): Driver {
        val loaders = listOfNotNull(Thread.currentThread().contextClassLoader, StoppingDriver::class.java.classLoader).distinct().asSequence()
        val found = DriverManager.getDrivers().asSequence() + loaders.flatMap { ServiceLoader.load(Driver::class.java, it).stream().toList() }.mapNotNull { runCatching(it::get).getOrNull() }
        return found.firstOrNull { it !is StoppingDriver && it.acceptsURL(url) }
            ?: throw SQLException("StoppingDriver passes the URL on to the driver of the database, and no driver on the class path takes it. Add that driver, or correct the URL.", "08001")
    }
}

/** The connections that [driver] opens for [url]. */
internal class DriverSource(private val driver: Driver, private val url: String, private val info: Properties) : DataSource {
    /** What tells this database from another one of the same service. */
    val id: Any = url to info

    override fun getConnection(): Connection =
        driver.connect(url, Properties().also { it.putAll(info) }) ?: throw SQLException("The driver ${driver.javaClass.name} did not take the URL.", "08001")

    override fun getConnection(user: String?, password: String?): Connection = throw SQLFeatureNotSupportedException()

    override fun getLogWriter(): PrintWriter? = null

    override fun setLogWriter(out: PrintWriter?): Unit = Unit

    override fun setLoginTimeout(seconds: Int): Unit = Unit

    override fun getLoginTimeout(): Int = 0

    override fun getParentLogger(): Logger = throw SQLFeatureNotSupportedException()

    override fun <T : Any?> unwrap(type: Class<T>): T = throw SQLException("There is no ${type.name} behind this.")

    override fun isWrapperFor(type: Class<*>): Boolean = false
}

/** The process that a search of this JVM runs now, for [StoppingDriver]: a framework that calls a driver hands it no [HostProcess]. */
@OptIn(ExperimentalKaitApi::class)
internal object RunningSearch {
    /** What a search is told of connections that say nothing of it. */
    interface Told {
        /** The service cannot be searched, because of [why]. */
        fun cannotGoOn(why: String)
    }

    private class Running(val process: HostProcess) {
        val databases = ConcurrentHashMap<Any, DataSource>()
    }

    private val running = ConcurrentHashMap<Told, Running>()

    /** [search] runs [process] from now on. */
    fun runs(search: Told, process: HostProcess) {
        running[search] = Running(process)
    }

    /** The history of [search] is over. */
    fun over(search: Told) {
        running -= search
    }

    /** Whether [StoppingDriver] has opened a connection for a process of any search. */
    @Volatile
    var opened = false
        private set

    fun connection(source: DriverSource): Connection {
        val now = running.entries.toList()
        if (now.size > 1) refuse("two searches run at the same time in this JVM, and StoppingDriver cannot tell whose connection it opens. Run them one after the other.")
        val process = now.singleOrNull()?.value ?: return unwatched(source.connection)
        opened = true
        return process.databases.computeIfAbsent(source.id) { process.process.stopping(source) }.connection
    }

    private fun refuse(why: String): Nothing {
        running.keys.forEach { it.cannotGoOn(why) }
        throw SQLException("This cannot be searched: $why", "08003")
    }

    /** [connection], opened while no search ran. It refuses to work in one, which would not see what it commits. */
    private fun unwatched(connection: Connection): Connection = Proxy.newProxyInstance(StoppingDriver::class.java.classLoader, arrayOf(Connection::class.java)) { self, method, args ->
        when (method.name) {
            "equals" -> return@newProxyInstance self === args[0]
            "hashCode" -> return@newProxyInstance System.identityHashCode(self)
            "createStatement", "prepareStatement", "prepareCall", "commit" -> if (running.isNotEmpty()) refuse(FROM_BEFORE)
        }
        try {
            method.invoke(connection, *args.orEmpty())
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    } as Connection

    private const val FROM_BEFORE = "the service uses a connection that a pool opened before this search began, so its commits would not be seen. " +
        "If its framework keeps running, turn the pool off in the test, on Quarkus with quarkus.datasource.jdbc.pooling-enabled=false. " +
        "If it is started for each process, start it, with its pool, in the block that builds the service."
}
