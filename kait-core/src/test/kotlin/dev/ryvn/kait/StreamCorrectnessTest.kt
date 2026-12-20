@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
            maxRetries = 1
        }
        val error = assertFailsWith<KaitTimeoutException> { agent.invoke("Hi") }
        assertTrue(error.perModelCall)
        assertEquals(1.seconds, error.timeout)
        assertEquals(2, attempts.get())
    }

    @Test
    fun heldTextDoesNotBlockMidStreamRetry() = runTest {
        val calls = AtomicInteger(0)
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                if (calls.incrementAndGet() == 1) {
                    emit(ModelChunk(textDelta = "partial "))
                    throw ProviderException(503, "provider unavailable")
                }
                emit(ModelChunk(textDelta = "good"))
                emit(ModelChunk(finishReason = FinishReason.Stop))
            }
        }
        val agent = createAgent {
            this.model = model
            streamOnlyAcceptedText = true
        }
        val events = agent.stream("hi").toList()
        assertEquals(2, calls.get())
        assertEquals(
            listOf("good"),
            events.filterIsInstance<AgentEvent.Token>().map { it.text },
        )
        assertEquals(
            "good",
            events.filterIsInstance<AgentEvent.Completed>().single().text,
        )
    }

    @Test
    fun modelCallTimeoutMustBePositive() = runTest {
        assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("hi")
                modelCallTimeout = 0.seconds
            }
        }
    }

    @Test
    fun aSlowStreamConsumerDoesNotTripModelCallTimeout() = runTest {
        val words = (1..200).map { "w$it " }
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.Reply(words.joinToString(""), chunks = words)))
            timeout = null
            modelCallTimeout = 5.seconds
        }
        val events = mutableListOf<AgentEvent>()
        val failure = runCatching {
            agent.stream("go").collect { delay(100.milliseconds); events += it }
        }.exceptionOrNull()
        assertNull(failure, "stream failed after ${events.size} events: $failure")
        assertEquals(words.joinToString(""), events.filterIsInstance<AgentEvent.Completed>().single().text)
    }

    @Test
    fun `a custom stream that ends without a finish reason completes as Stop`() = runTest {
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse = error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                emit(ModelChunk(textDelta = "Hello "))
                emit(ModelChunk(textDelta = "there"))
            }
        }
        val agent = createAgent { this.model = model; maxRetries = 0 }
        val completed = agent.stream("hi").toList().filterIsInstance<AgentEvent.Completed>().single()
        assertEquals("Hello there", completed.text)
        assertEquals(FinishReason.Stop, completed.finishReason)
    }
}
