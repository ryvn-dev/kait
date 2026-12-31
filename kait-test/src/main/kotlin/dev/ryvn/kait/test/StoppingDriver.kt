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
 * calls [DriverManager] itself, see [replaceDrivers].
 */
@ExperimentalKaitApi
public class StoppingDriver : Driver {
    private val drivers = ConcurrentHashMap<String, Driver>()

    /** The drivers that this one stands in place of, which are asked first for a URL. */
    private var former = emptyList<Driver>()

    override fun acceptsURL(url: String?): Boolean = url != null && url.startsWith("jdbc:")

    override fun connect(url: String?, info: Properties?): Connection? {
        if (url == null || !acceptsURL(url)) return null
        if (RunningSearch.isOn) besideThis(url)?.let { RunningSearch.refuse(passedBy(it)) }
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
        val found = former.asSequence() + DriverManager.getDrivers().asSequence() + onClassPath()
        return found.firstOrNull { it !is StoppingDriver && it.acceptsURL(url) }
            ?: throw SQLException("StoppingDriver passes the URL on to the driver of the database, and no driver on the class path takes it. Add that driver, or correct the URL.", "08001")
    }

    /**
     * The driver that [DriverManager] goes on to for [url] when this one throws; null when there is none, or when this one is not registered,
     * as that of a pool is not.
     */
    private fun besideThis(url: String): Driver? {
        val registered = DriverManager.getDrivers().toList()
        return if (registered.none { it === this }) null else registered.firstOrNull { it !is StoppingDriver && it.acceptsURL(url) }
    }

    private fun passedBy(driver: Driver): String =
        "the driver ${driver.javaClass.name} is registered with DriverManager beside StoppingDriver. DriverManager goes on to it when a stopped process " +
            "gets no connection, and the search does not see what is done there. Call StoppingDriver.replaceDrivers() before the search: it takes every " +
            "other driver out. If that was done, this driver was registered since, by DriverManager.registerDriver(...) or by a driver class that was " +
            "loaded only then. Do that before replaceDrivers()."

    /** What [replaceDrivers] took out, until it is put back. */
    private class Replaced(private val former: List<Driver>, private val driver: Driver) : AutoCloseable {
        override fun close(): Unit = synchronized(lock) {
            if (current !== this) return
            val since = DriverManager.getDrivers().toList().filter { it !== driver }
            current = null
            change(out = since + driver, back = former + since)?.let { throw it }
        }
    }

    public companion object {
        private val lock = Any()

        /** What was returned last and is not closed yet. */
        private var current: Replaced? = null

        /** The drivers that a file of the class path names. One that registers itself does so when its class is loaded here. */
        private fun onClassPath(): Sequence<Driver> =
            listOfNotNull(Thread.currentThread().contextClassLoader, StoppingDriver::class.java.classLoader).distinct().asSequence()
                .flatMap { ServiceLoader.load(Driver::class.java, it).stream().toList() }.mapNotNull { runCatching(it::get).getOrNull() }

        /**
         * Takes [out] out of [DriverManager] and registers [back], in that order. What one step throws keeps no other from being done:
         * a driver may refuse to be taken out. The first exception is returned, with the others suppressed in it.
         */
        private fun change(out: List<Driver>, back: List<Driver>): Throwable? {
            var first: Throwable? = null
            fun attempt(step: () -> Unit) {
                try {
                    step()
                } catch (failure: Throwable) {
                    first = first?.with(failure) ?: failure
                }
            }
            out.forEach { attempt { DriverManager.deregisterDriver(it) } }
            back.forEach { attempt { DriverManager.registerDriver(it) } }
            return first
        }

        private fun Throwable.with(other: Throwable): Throwable = also { if (it !== other) it.addSuppressed(other) }

        /**
         * Puts one [StoppingDriver] in the place of every driver that is registered with [DriverManager], until the result is closed:
         * for a service that opens its connections with `DriverManager.getConnection(url)`. The service and the URL stay as they are.
         *
         * ```
         * StoppingDriver.replaceDrivers().use {
         *     verifyEffects(app = { UrlDesk(kept { newDatabase() }) }) { call("cancel") { it.cancel("b1") } }
         * }
         * ```
         *
         * In Java it goes into a `try (...)`. With several such tests in a class, keep the result in a field and close it after each
         * test. Closing it registers the former drivers again, in their former order; closing it twice does nothing more. Meanwhile
         * this driver asks the former ones for each connection, so the database is reached as before.
         *
         * The others have to go, as [DriverManager] asks its drivers in turn. One that comes first opens connections that the search does
         * not see. One that comes after gives a connection to a process that has stopped, because [DriverManager] goes on to the next
         * driver when one throws. So nothing may register a driver of the database while this is open. The search fails and says so when
         * it meets one after this driver, and closing leaves that one registered.
         *
         * Close the result only when the search has ended. After that the former drivers open the connections, and a search that still
         * runs does not see them. All tests of a JVM share [DriverManager]: no other test may open connections in the meantime. A second
         * call throws [IllegalStateException] until the first result is closed.
         *
         * A driver that throws while it is taken out or registered fails this call, or the closing, with its exception. The former
         * drivers are registered after that all the same, but one that could not be taken out then stands in front.
         */
        @JvmStatic
        public fun replaceDrivers(): AutoCloseable = synchronized(lock) {
            check(current == null) {
                "StoppingDriver.replaceDrivers() was called before, and what it returned is not closed yet. Close it at the end of each test, with use { } in " +
                    "Kotlin or try (...) in Java, and run two such tests one after the other: all tests of a JVM share DriverManager."
            }
            onClassPath().toList() // Loads each class now, so that none registers its driver while this is open.
            val former = DriverManager.getDrivers().toList()
            val driver = StoppingDriver().also { it.former = former }
            change(out = former, back = listOf(driver))?.let { failure ->
                change(out = listOf(driver), back = former)?.let { failure.with(it) }
                throw failure
            }
            Replaced(former, driver).also { current = it }
        }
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

    /** Whether a search runs a process now. */
    val isOn: Boolean get() = running.isNotEmpty()

    fun refuse(why: String): Nothing {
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
