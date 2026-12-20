package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
data class LowCity(val city: String)

class RunBoundsTest {
    @Test
    fun toolsOnFinalStepDoNotExecute() = runTest {
        val runs = AtomicInteger(0)
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "loop", arguments = buildJsonObject { put("city", "X") }),
            FakeStep.ToolCallStep(name = "loop", arguments = buildJsonObject { put("city", "X") }),
        )
        val agent = createAgent {
            this.model = model
            maxSteps = 2
            tools {
                readTool<LowCity>("loop", "Loops") {
                    runs.incrementAndGet()
                    "again"
                }
            }
        }
        assertFailsWith<MaxStepsExceededException> { agent.invoke("Go") }
        assertEquals(1, runs.get())
    }

    @Test
    fun toolOwnTimeoutBecomesToolErrorNotRunAbort() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "slow", arguments = buildJsonObject { put("city", "X") }),
            FakeStep.Reply("recovered"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<LowCity>("slow", "Slow") {
                    kotlinx.coroutines.withTimeout(10.milliseconds) { delay(1_000) }
                    "never"
                }
            }
        }
        val result = agent.invoke("Go")
        assertEquals("recovered", result.text)
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(toolResult.isError)
        assertTrue("timed out" in toolResult.text)
    }

    @Test
    fun inMemoryCheckpointerEvictsLeastRecentlyUsedThreads() = runTest {
        val checkpointer = InMemoryCheckpointer(maxConversations = 2)
        checkpointer.save("a", listOf(Message.User("a")))
        checkpointer.save("b", listOf(Message.User("b")))
        checkpointer.load("a")
        checkpointer.save("c", listOf(Message.User("c")))
        assertTrue(checkpointer.load("b").isEmpty())
        assertEquals(1, checkpointer.load("a").size)
        assertEquals(1, checkpointer.load("c").size)
    }

    @Test
    fun retryAfterIsCapped() = runTest {
        var attempts = 0
        val middleware = retryMiddleware<Unit>(
            maxRetries = 1,
            maxRetryAfter = 1.milliseconds,
        )
        val request = ModelRequest(
            model = FakeModel.scripted("ok"),
            messages = emptyList(),
        )
            .withTools(emptyList())
            .withStep(0)
        val response = middleware.wrapModelCall(request, Unit) {
            attempts++
            if (attempts == 1) {
                throw RateLimitException(3600.seconds, "slow down")
            }
            ModelResponse(Message.Assistant("ok"), Usage(), FinishReason.Stop)
        }
        assertEquals("ok", response.message.text)
        assertEquals(2, attempts)
    }
}
