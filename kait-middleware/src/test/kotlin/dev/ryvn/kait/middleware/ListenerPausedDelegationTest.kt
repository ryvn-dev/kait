@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.streamResume
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** A listener is told of a call to a child agent once, when the child returned, however often the child paused before. */
class ListenerPausedDelegationTest {
    @Serializable
    private data class Reserve(val item: String)

    private class Heard : AgentListener<Unit> {
        val calls = mutableListOf<ToolCallRecord>()

        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
            calls += call
        }
    }

    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val store = InMemoryExecutionStore()
    private val elapsed = TestTimeSource()
    private val heard = Heard()

    /** A model that takes five seconds to call [tool] and then answers at once with what the call returned. */
    private fun callsOnce(tool: String, arguments: JsonObject): ChatModel = FakeModel { request ->
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            elapsed += 5.seconds
            ModelResponse(Message.Assistant("", listOf(ToolCall("$tool-1", tool, arguments))), finishReason = FinishReason.ToolCalls)
        } else {
            ModelResponse(Message.Assistant("got: ${output.text}"))
        }
    }

    /** An agent that hands a reservation, which needs a person, to a child agent, with [inner] between it and the listener. */
    private fun shop(
        inner: suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult = { request, handler -> handler(request) },
    ): SimpleAgent {
        val stock = createAgent {
            model = callsOnce("reserve", buildJsonObject { put("item", "lamp") })
            executionStore = store
            tools {
                writeTool<Reserve>(
                    "reserve", "Reserves an item.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, _ -> "reserve:${request.item}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "stock@1" },
                        approvers = { _, decidedBy -> decidedBy == "manager-bob" },
                        expiresIn = 30.minutes,
                    ),
                ) { request, _, _ ->
                    elapsed += 2.seconds
                    "the ${request.item}"
                }
            }
        }
        return createAgent {
            model = callsOnce("stock", buildJsonObject { put("message", "Reserve the lamp") })
            executionStore = store
            childAgent("stock", stock, "Reserves items in stock.") { _, _ -> ToolDecision.Allow }
            middleware {
                use(listenerMiddleware(heard, timeSource = elapsed))
                wrapToolCall { request, handler -> inner(request, handler) }
            }
        }
    }

    private fun List<TurnEvent>.finished(tool: String): List<AgentEvent.ToolFinished> =
        filterIsInstance<TurnEvent.Progress>().map { it.event }.filterIsInstance<AgentEvent.ToolFinished>().filter { it.name == tool }

    @Test
    fun `a delegation that pauses is told once, when it ends, as the stream says`() = runBlocking {
        val shop = shop()

        val paused = assertIs<Turn.AwaitingApproval>(shop.start("Reserve", runId = "r1", owner = owner))
        assertEquals(emptyList(), heard.calls)

        assertIs<Turn.AwaitingApproval>(shop.resume("r1", owner))
        assertEquals(emptyList(), heard.calls)

        val approval = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")
        elapsed += 10.minutes
        val items = shop.streamResume("r1", owner, approval).toList()

        assertEquals("got: got: the lamp", assertIs<Turn.Completed>(items.last()).result.text)
        val call = heard.calls.single()
        assertEquals("stock", call.name)
        assertEquals("r1", call.runId)
        assertEquals(false, call.isError)
        assertNull(call.error)
        assertEquals(ToolCallOutcome.Completed, call.outcome)
        assertEquals(items.finished("stock").single().outcome, call.outcome)
        assertEquals(2.seconds, call.duration, "neither the wait nor the part before the pause counts")
    }

    @Test
    fun `a pause is not told whatever a middleware inside the listener makes of it`() = runBlocking {
        var auditFails = true
        val shop = shop { request, handler ->
            val result = handler(request)
            if (auditFails) error("the audit log is full")
            result.withText("audited: ${result.text}")
        }

        assertFailsWith<IllegalStateException> { shop.start("Reserve", runId = "r1", owner = owner) }
        assertEquals(emptyList(), heard.calls)

        auditFails = false
        val paused = assertIs<Turn.AwaitingApproval>(shop.resume("r1", owner))
        assertEquals(emptyList(), heard.calls)

        val approval = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")
        val items = shop.streamResume("r1", owner, approval).toList()

        assertIs<Turn.Completed>(items.last())
        assertEquals(listOf(items.finished("stock").single().outcome), heard.calls.map { it.outcome })
    }
}
