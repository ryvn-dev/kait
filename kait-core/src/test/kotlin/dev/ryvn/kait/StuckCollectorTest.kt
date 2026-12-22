@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class StuckInput(val item: String)

/** Application code told of a failed or cancelled call holds the run up for a bounded time only. */
class StuckCollectorTest {
    private val arguments = buildJsonObject { put("item", "a") }

    @Test
    fun `a collector stuck on the end of a cancelled call holds the run's timeout for 10 seconds at most`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("unused")
            timeout = 5.seconds
            tools { readTool<StuckInput>("lookup", "Reads") { awaitCancellation() } }
        }
        val error = assertFailsWith<KaitTimeoutException> {
            agent.runScope(Unit, events = { if (it is AgentEvent.ToolFinished) delay(1.hours) }) {
                tools.call(ToolCall("c1", "lookup", arguments), 0, 0)
            }
        }
        assertEquals(5.seconds, error.timeout)
        assertEquals(15_000, currentTime)
    }

    @Test
    fun `a collector that left never holds the run up`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("lookup", arguments), FakeStep.reply("unused"))
            tools {
                readTool<StuckInput>("lookup", "Reads") {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        val collecting = launch { agent.stream("go").collect { if (it is AgentEvent.ToolStarted) awaitCancellation() } }
        entered.await()
        collecting.cancelAndJoin()
        assertEquals(0, currentTime)
    }

    @Test
    fun `a stuck recorder of an interrupted write is stopped and named in the cancellation`() = runTest {
        val cancellation = CancellationException("cut")
        InterruptedWriteRecorder { _, _ -> delay(1.hours) }
            .record(ToolCall("c1", "book", arguments), ToolResult("c1", "unknown", isError = true), cancellation)
        assertEquals(10_000, currentTime)
        val overrun = cancellation.suppressed.single()
        assertTrue("'book'" in overrun.message!! && "10s" in overrun.message!!, overrun.message)
    }

    @Test
    fun `a limit middleware called outside a run is refused with KAIT-E125, not counted for the whole process`() = runTest {
        var called = 0
        val request = ModelRequest(model = FakeModel.scripted("ok"), messages = emptyList())
        val limit = modelCallLimitMiddleware<Unit>(1)
        repeat(2) {
            val error = assertFailsWith<KaitConfigurationException> {
                limit.wrapModelCall(request, Unit) {
                    called++
                    ModelResponse(Message.Assistant("ok"))
                }
            }
            assertEquals("KAIT-E125", error.code)
            assertTrue("modelCallLimitMiddleware" in error.message!!, error.message)
        }
        assertEquals(0, called)

        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("lookup", arguments), FakeStep.reply("done"))
            middleware { use(toolCallLimitMiddleware(1)) }
            tools { readTool<StuckInput>("lookup", "Reads") { "found" } }
        }
        assertEquals("done", agent.invoke("go").text)
    }
}
