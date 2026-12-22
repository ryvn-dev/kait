package dev.ryvn.kait.middleware

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

private class BrokenSink : AgentListener<Unit> {
    override suspend fun onRunStart(context: Unit) {
        throw IllegalStateException("sink down")
    }

    override suspend fun onRunEnd(run: RunSummary, context: Unit) {
        throw IllegalStateException("sink still down")
    }
}

class ListenerFailureLoggingTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    @Test
    fun `a listener failure is logged at WARN once per listener by default and the run completes`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("first", "second")
            middleware { use(listenerMiddleware(BrokenSink())) }
        }

        assertEquals("first", agent.invoke("go").text)
        assertEquals("second", agent.invoke("again").text)

        val lines = CapturedLogs.from("dev.ryvn.kait")
        assertEquals(listOf(Level.WARN), lines.map { it.level }, lines.toString())
        assertEquals("sink down", lines.single().throwable?.message)
        assertEquals(BrokenSink::class.java.name, lines.single().keyValues["listener"])
    }

    @Test
    fun `each listener gets its own first warning`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("done")
            middleware {
                use(listenerMiddleware(BrokenSink()))
                use(listenerMiddleware(BrokenSink()))
            }
        }

        agent.invoke("go")

        assertEquals(2, CapturedLogs.from("dev.ryvn.kait").count { it.level == Level.WARN })
    }

    @Test
    fun `an application's own onListenerError replaces the default warning`() = runTest {
        val reported = mutableListOf<Throwable>()
        val agent = createAgent {
            model = FakeModel.scripted("done")
            middleware { use(listenerMiddleware(BrokenSink(), onListenerError = { reported += it })) }
        }

        agent.invoke("go")

        assertEquals(listOf("sink down", "sink still down"), reported.map { it.message })
        assertTrue(CapturedLogs.from("dev.ryvn.kait").isEmpty(), CapturedLogs.all().toString())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a listener stuck on a failed call is stopped after 10 seconds and reported`() = runTest {
        val stuck = object : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) = delay(1.hours)
        }
        val reported = mutableListOf<Throwable>()
        val agent = createAgent {
            model = FakeModel { throw ProviderException(400, "bad request") }
            middleware { use(listenerMiddleware(stuck, onListenerError = { reported += it })) }
        }

        val error = assertFailsWith<ProviderException> { agent.invoke("go") }

        assertEquals(10_000, currentTime)
        assertEquals(error.suppressed.toList(), reported)
        assertTrue("was stopped 10s after" in reported.single().message!!, reported.single().message)
    }
}
