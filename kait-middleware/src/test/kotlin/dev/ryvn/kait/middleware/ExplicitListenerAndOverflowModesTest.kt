package dev.ryvn.kait.middleware

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ExplicitListenerContinueModeTest {
    @Test
    fun `ListenerFailureBehavior Continue reports the failure and completes the run`() = runTest {
        val reported = mutableListOf<Throwable>()
        val listener = object : AgentListener<Unit> {
            override suspend fun onRunStart(context: Unit) {
                throw IllegalStateException("sink down")
            }
        }
        val agent = createAgent {
            model = FakeModel.scripted("done")
            middleware {
                use(
                    listenerMiddleware(
                        listener,
                        onListenerFailure = ListenerFailureBehavior.Continue,
                        onListenerError = { reported += it },
                    ),
                )
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(listOf("sink down"), reported.map { it.message })
    }
}

class ExplicitToolOutputTruncateModeTest {
    @Test
    fun `ToolOutputOverflow Truncate keeps the head of oversized output with a notice`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(
                name = "lookup",
                arguments = buildJsonObject { put("city", "A") },
                id = "call_1",
            ),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "0123456789".repeat(5) } }
            middleware {
                use(toolOutputLimitMiddleware(12, onOverflow = ToolOutputOverflow.Truncate))
            }
        }
        assertEquals("Done.", agent.invoke("go").text)
        val toolOutput = model.requests.last().messages
            .joinToString("\n") { it.toString() }
        assertTrue("012345678901" in toolOutput, toolOutput)
        assertTrue("This output is not whole" in toolOutput, toolOutput)
        assertTrue("0123456789".repeat(5) !in toolOutput, toolOutput)
    }
}
