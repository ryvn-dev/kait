package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class CorrectnessSentiment(val label: String, val score: Double)

class StreamCorrectnessTest {
    @Test
    fun missingFieldIsExposedWithRawReply() = runTest {
        val raw = """{"label":"positive"}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify")
        }
        assertEquals("score", error.field)
        assertEquals(raw, error.rawReply)
        assertTrue(raw !in error.message!!)
    }

    @Test
    fun wrongTypeFieldIsExposedWithRawReply() = runTest {
        val raw = """{"label":"positive","score":"high"}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify")
        }
        assertEquals("score", error.field)
        assertEquals(raw, error.rawReply)
    }

    @Test
    fun domainFailureExposesRawReply() = runTest {
        val raw = """{"label":"positive","score":2.0}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify") { "score out of range" }
        }
        assertEquals(StructuredOutputFailure.Domain, error.causeKind)
        assertEquals(raw, error.rawReply)
        assertTrue("score out of range" in error.message!!)
    }

    @Test
    fun modelCallTimeoutBoundsEachAttemptAndRetriesAreCounted() = runTest {
        val attempts = AtomicInteger(0)
        val model = FakeModel { request ->
            attempts.incrementAndGet()
            delay(10.seconds)
            ModelResponse(Message.Assistant("late"))
        }
        val agent = createAgent {
            this.model = model
            timeout = null
            modelCallTimeout = 1.seconds
            retries = 1
        }
        val error = assertFailsWith<KaitTimeoutException> { agent.invoke("Hi") }
        assertTrue(error.perModelCall)
        assertEquals(1.seconds, error.timeout)
        assertEquals(2, attempts.get())
    }

    @Test
    fun modelCallTimeoutMustBePositive() = runTest {
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("hi")
                modelCallTimeout = 0.seconds
            }
        }
    }
}
