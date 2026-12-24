package dev.ryvn.kait.testlogging

import org.slf4j.ILoggerFactory
import org.slf4j.IMarkerFactory
import org.slf4j.Logger
import org.slf4j.Marker
import org.slf4j.event.Level
import org.slf4j.event.LoggingEvent
import org.slf4j.helpers.AbstractLogger
import org.slf4j.helpers.BasicMDCAdapter
import org.slf4j.helpers.BasicMarkerFactory
import org.slf4j.helpers.MessageFormatter
import org.slf4j.spi.LoggingEventAware
import org.slf4j.spi.MDCAdapter
import org.slf4j.spi.SLF4JServiceProvider
import java.util.concurrent.ConcurrentHashMap

/** One log line a library module wrote during a test. */
class CapturedLog(
    val level: Level,
    val logger: String,
    val message: String,
    val keyValues: Map<String, Any?>,
    val throwable: Throwable?,
) {
    override fun toString(): String = "$level $logger $message $keyValues ${throwable?.let { it::class.simpleName }}"
}

/**
 * Every line logged through SLF4J in this test JVM, in order; tests clear it before the code under test runs.
 *
 * Adding a line costs the same however many there are: a JDBC driver traces every statement here, some hundred
 * thousand lines in one test, and a list that copies itself for each made the tests slower the longer the JVM ran.
 */
object CapturedLogs {
    private val lines = ArrayList<CapturedLog>()

    fun clear() = synchronized(lines) { lines.clear() }

    fun all(): List<CapturedLog> = synchronized(lines) { lines.toList() }

    fun from(loggerPrefix: String): List<CapturedLog> = all().filter { it.logger.startsWith(loggerPrefix) }

    internal fun add(line: CapturedLog) {
        synchronized(lines) { lines += line }
    }
}

private class CapturingLogger(loggerName: String) : AbstractLogger(), LoggingEventAware {
    init {
        name = loggerName
    }

    override fun isTraceEnabled(): Boolean = true
    override fun isTraceEnabled(marker: Marker?): Boolean = true
    override fun isDebugEnabled(): Boolean = true
    override fun isDebugEnabled(marker: Marker?): Boolean = true
    override fun isInfoEnabled(): Boolean = true
    override fun isInfoEnabled(marker: Marker?): Boolean = true
    override fun isWarnEnabled(): Boolean = true
    override fun isWarnEnabled(marker: Marker?): Boolean = true
    override fun isErrorEnabled(): Boolean = true
    override fun isErrorEnabled(marker: Marker?): Boolean = true

    override fun getFullyQualifiedCallerName(): String? = null

    override fun handleNormalizedLoggingCall(
        level: Level,
        marker: Marker?,
        messagePattern: String?,
        arguments: Array<out Any?>?,
        throwable: Throwable?,
    ) {
        CapturedLogs.add(CapturedLog(level, name, format(messagePattern, arguments), emptyMap(), throwable))
    }

    override fun log(event: LoggingEvent) {
        val keyValues = event.keyValuePairs.orEmpty().associate { it.key to it.value }
        CapturedLogs.add(CapturedLog(event.level, name, format(event.message, event.argumentArray), keyValues, event.throwable))
    }

    private fun format(pattern: String?, arguments: Array<out Any?>?): String =
        MessageFormatter.basicArrayFormat(pattern, arguments?.let { arrayOf(*it) })
}

private class CapturingLoggerFactory : ILoggerFactory {
    private val loggers = ConcurrentHashMap<String, Logger>()

    override fun getLogger(name: String): Logger = loggers.computeIfAbsent(name) { CapturingLogger(it) }
}

/** SLF4J provider for the tests of the library modules, found through `META-INF/services`. */
class CapturingServiceProvider : SLF4JServiceProvider {
    private val loggerFactory = CapturingLoggerFactory()
    private val markerFactory = BasicMarkerFactory()
    private val mdcAdapter = BasicMDCAdapter()

    override fun getLoggerFactory(): ILoggerFactory = loggerFactory
    override fun getMarkerFactory(): IMarkerFactory = markerFactory
    override fun getMDCAdapter(): MDCAdapter = mdcAdapter
    override fun getRequestedApiVersion(): String = "2.0.99"
    override fun initialize() = Unit
}
