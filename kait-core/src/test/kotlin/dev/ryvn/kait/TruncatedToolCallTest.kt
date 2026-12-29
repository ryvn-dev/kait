@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class Refund(val cents: Int)

class TruncatedToolCallTest {
    private val refunds = CopyOnWriteArrayList<Int>()

    private fun agent(model: ChatModel, throwErrors: Boolean = false, history: Checkpointer? = null): Agent<Unit> = createAgent<Unit> {
        this.model = model
        checkpointer = history
        maxRetries = 0
        throwOnToolError = throwErrors
        tools {
            writeTool<Refund>(
                "refund", "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "refund:${input.cents}" },
            ) { input, _, _ ->
                refunds += input.cents
                "refunded"
            }
        }
    }

    /** A reply cut off at the output-token limit whose tool call arguments still parse. */
    private fun cutOff(): FakeStep =
        (FakeStep.toolCall("refund", buildJsonObject { put("cents", 10) }) as FakeStep.ToolCallStep)
            .withFinishReason(FinishReason.Length)

    @Test
    fun `a write tool call truncated by LENGTH is not run in a streamed run and is reported rejected`() = runTest {
        val model = FakeModel.ofSteps(cutOff(), FakeStep.reply("I could not finish the refund."))
        val events = agent(model).stream("refund 10", context = Unit).toList()

        assertTrue(refunds.isEmpty())
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue("finishReason=LENGTH" in finished.result, finished.result)
        val output = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("not executed" in output.text, output.text)
    }

    @Test
    fun `a write tool call truncated by LENGTH is answered in the saved conversation, which the next message goes on from`() = runTest {
        val history = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(cutOff(), FakeStep.reply("I could not finish the refund."), FakeStep.reply("Nothing was refunded."))
        val agent = agent(model, history = history)

        agent.invoke("refund 10", context = Unit, conversationId = "t1")

        val saved = history.load("t1")
        assertEquals(1, saved.filterIsInstance<Message.Assistant>().sumOf { it.toolCalls.size }, saved.toString())
        assertProtocolValid(saved)
        val output = saved.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError && "not executed" in output.text, output.text)

        assertEquals("Nothing was refunded.", agent.invoke("And now?", context = Unit, conversationId = "t1").text)
        assertEquals(saved + Message.User("And now?"), model.requests.last().messages)
        assertTrue(refunds.isEmpty())
    }

    @Test
    fun `a write tool call truncated by LENGTH fails the run under throwOnToolError without running`() = runTest {
        val thrown = assertFailsWith<ToolException> {
            agent(FakeModel.ofSteps(cutOff()), throwErrors = true).invoke("refund 10", context = Unit)
        }
        assertTrue("finishReason=LENGTH" in thrown.message!!, thrown.message)
        assertTrue(refunds.isEmpty())
    }

    @Test
    fun `a run scope tool port refuses a tool call from a truncated model reply`() = runTest {
        val (response, result) = agent(FakeModel.ofSteps(cutOff())).runScope(Unit) {
            val response = model.complete(
                ModelPortRequest(listOf(Message.User("refund 10"))).withTools(tools.tools),
            )
            response to tools.call(response.message.toolCalls.single(), step = 0, index = 0)
        }

        assertEquals(FinishReason.Length, response.finishReason)
        assertTrue(refunds.isEmpty())
        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertTrue(result.isError)
        assertTrue("finishReason=LENGTH" in result.text, result.text)
    }

    @Test
    fun `a run scope tool port still runs a call the strategy builds itself at that step`() = runTest {
        val result = agent(FakeModel.ofSteps(cutOff())).runScope(Unit) {
            model.complete(ModelPortRequest(listOf(Message.User("refund 10"))).withTools(tools.tools))
            tools.call(ToolCall("own_1", "refund", buildJsonObject { put("cents", 10) }), step = 0, index = 0)
        }

        assertEquals(ToolCallOutcome.Completed, result.outcome)
        assertEquals(listOf(10), refunds.toList())
    }

    @Test
    fun `a step limit reached through truncated tool calls counts none of them as completed`() = runTest {
        val truncated = FakeStep.ToolCallStep(
            name = "refund",
            arguments = buildJsonObject { put("cents", 10) },
            finishReason = FinishReason.Length,
        )
        val error = assertFailsWith<MaxStepsExceededException> {
            createAgent<Unit> {
                model = FakeModel(List(4) { truncated })
                maxRetries = 0
                maxSteps = 3
                tools {
                    writeTool<Refund>(
                        "refund", "Refund an order",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> "refund:${input.cents}" },
                    ) { input, _, _ ->
                        refunds += input.cents
                        "refunded"
                    }
                }
            }.invoke("Refund 10 cents", context = Unit)
        }
        assertEquals("KAIT-E101", error.code)
        assertEquals(emptyList(), refunds.toList())
        assertEquals(emptyList(), error.completedToolCalls)
        assertTrue(
            "asked for: refund (error); refund (error); refund (error). 0 tool call(s) ran, " in error.message!!,
            error.message,
        )
    }

    @Test
    fun `a step limit message counts the calls that ran, not the ones refused before running`() = runTest {
        val error = assertFailsWith<MaxStepsExceededException> {
            createAgent<Unit> {
                model = FakeModel.ofSteps(
                    FakeStep.ToolCallStep(name = "refund", arguments = buildJsonObject { put("cents", 10) }),
                    FakeStep.ToolCallStep(name = "missing"),
                    FakeStep.ToolCallStep(name = "refund", arguments = buildJsonObject { put("cents", 20) }),
                )
                maxRetries = 0
                maxSteps = 3
                tools {
                    writeTool<Refund>(
                        "refund", "Refund an order",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> "refund:${input.cents}" },
                    ) { input, _, _ ->
                        refunds += input.cents
                        "refunded"
                    }
                }
            }.invoke("Refund twice", context = Unit)
        }
        assertEquals(listOf(10), refunds.toList())
        assertEquals(listOf("refund"), error.completedToolCalls)
        assertTrue(
            "asked for: refund; missing (error); refund (no result). 1 tool call(s) ran, " in error.message!!,
            error.message,
        )
    }
}
