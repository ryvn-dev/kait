@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.streamResume
import dev.ryvn.kait.streamTurn
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/**
 * Three reports about a turn that waited for a person's approval and went on. Each test is one sentence about what the
 * caller reads afterwards; none needs anything but an agent, the in-memory store and a middleware that answers a call.
 */
class PausedTurnReportsTest {
    @Serializable
    private data class Room(val id: String)

    /** [kept], with a save of the run that a test can make fail. */
    private class Store(val kept: InMemoryExecutionStore) : ExecutionStore by kept, RunLeases, RunRecords {
        var saveRun: suspend (String, RunStatus, suspend () -> Long) -> Long = { _, _, save -> save() }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
            saveRun(runId, status) { kept.saveRun(runId, status, state, expectedVersion) }

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = kept.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = kept.checkRunLease(runId)

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) = kept.appendRunEvent(runId, eventId, event)

        override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)
    }

    private val store = Store(InMemoryExecutionStore())
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val room = buildJsonObject { put("id", "r-7") }

    private fun calls(vararg calls: ToolCall) = ModelResponse(Message.Assistant("", calls.toList()))

    /** A write that bob has to approve. */
    private fun ToolsBuilder<Unit>.book() {
        writeTool<Room>(
            "book", "Books a room.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { room, _ -> "book:${room.id}" },
            approval = requireApproval(
                principal = { _, _ -> "alice" },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "rooms@1" },
                approvers = { _, decidedBy -> decidedBy == "bob" },
                expiresIn = 30.minutes,
            ),
        ) { _, _, _ -> "the room is booked" }
    }

    /**
     * An agent whose one call, `stock`, hands the booking to a child agent; the child's write waits for bob. [around] is
     * a middleware around `stock`, and can change between the start and the resume.
     */
    private fun delegating(around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult): SimpleAgent {
        val child = createAgent {
            model = FakeModel { request ->
                val wrote = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
                if (wrote != null) ModelResponse(Message.Assistant("got: ${wrote.text}")) else calls(ToolCall("call-c", "book", room))
            }
            maxRetries = 0
            executionStore = store
            tools { book() }
        }
        return createAgent {
            model = FakeModel { request ->
                if (request.messages.any { it is Message.ToolOutput }) return@FakeModel ModelResponse(Message.Assistant("done"))
                calls(ToolCall("call-1", "stock", buildJsonObject { put("message", "Book the room") }))
            }
            maxRetries = 0
            executionStore = store
            childAgent("stock", child, "Books rooms.") { _, _ -> ToolDecision.Allow }
            middleware { wrapToolCall { request, handler -> around(request) { handler(request) } } }
        }
    }

    /** The outcomes of the ToolFinished events for `stock` in one part of a turn, and how that part ended. */
    private suspend fun streamed(part: Flow<TurnEvent>): Pair<List<ToolCallOutcome>, Any> {
        val finished = mutableListOf<ToolCallOutcome>()
        var end: Any = "nothing"
        try {
            part.collect { item ->
                if (item !is TurnEvent.Progress) end = item
                else (item.event as? AgentEvent.ToolFinished)?.takeIf { it.name == "stock" }?.let { finished += it.outcome }
            }
        } catch (e: Exception) {
            end = e
        }
        return finished to end
    }

    @Test
    fun `a read that a cache answered is not listed as a call that ran, also after the turn waited for approval`() = runTest {
        val agent = createAgent {
            model = FakeModel { calls(ToolCall("call-1", "look", room), ToolCall("call-2", "book", room)) }
            maxSteps = 2
            executionStore = store
            tools {
                book()
                readTool<Room>("look", "Looks at a room.") { error("The handler ran.") }
            }
            middleware {
                wrapToolCall { request, handler ->
                    if (request.call.name == "book") handler(request) else ToolResult(request.call.id, "answered from a cache")
                }
            }
        }
        val waiting = assertIs<Turn.AwaitingApproval>(agent.start("go", "r1", owner = owner)).approvals.single()

        val stopped = runCatching { agent.resume("r1", owner, ApprovalDecision.approve(waiting.approvalId, by = "bob")) }.exceptionOrNull()

        assertEquals(listOf("book"), assertIs<MaxStepsExceededException>(stopped).completedToolCalls)
    }

    @Test
    fun `the run record says a middleware answered the call, when it answers after the call waited for approval`() = runTest {
        var around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult = { _, handler -> handler() }
        val agent = delegating { request, handler -> around(request, handler) }
        assertIs<Turn.AwaitingApproval>(agent.start("go", "r1", owner = owner))

        around = { request, _ -> ToolResult(request.call.id, "answered from a cache") }
        assertIs<Turn.Completed>(agent.resume("r1", owner))

        val ends = store.runRecord("r1").getValue("events").jsonArray.map { it.jsonObject }.mapNotNull { event ->
            val outcome = event["outcome"]?.jsonPrimitive?.content
            when (event.getValue("kind").jsonPrimitive.content) {
                "tool.moved" -> outcome
                "tool.substituted" -> "$outcome without its handler"
                else -> null
            }
        }
        assertEquals(listOf("Completed without its handler"), ends)
    }

    /** What a resume streams of a call to the write tool `book` whose end is in the run's record: [handler] ran before the turn's last save failed. */
    private suspend fun plainCall(throwing: Boolean, handler: suspend () -> String): Triple<List<ToolCallOutcome?>, List<ToolCallOutcome?>, Int> {
        var ran = 0
        val agent = createAgent {
            model = FakeModel { request ->
                if (request.messages.any { it is Message.ToolOutput }) ModelResponse(Message.Assistant("done")) else calls(ToolCall("call-1", "book", room))
            }
            executionStore = store
            throwOnToolError = throwing
            tools {
                writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> it.id }) { _, _, _ ->
                    ran++
                    handler()
                }
            }
        }
        suspend fun outcomes(turn: Flow<TurnEvent>): List<ToolCallOutcome?> {
            val outcomes = mutableListOf<ToolCallOutcome?>()
            try {
                turn.collect { item -> ((item as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.let { outcomes += it.outcome } }
            } catch (_: Exception) {
            }
            return outcomes
        }
        var ended = false
        store.saveRun = { _, status, save -> if (ran > 0 && (status == RunStatus.Finished || !throwing)) throw IOException("reset").also { ended = true } else save() }
        val first = outcomes(agent.streamTurn("go", "r1", owner = owner))
        assertEquals(true, ended)
        store.saveRun = { _, _, save -> save() }
        return Triple(first, outcomes(agent.streamResume("r1", owner)), ran)
    }

    @Test
    fun `a call to a plain tool whose end is recorded is streamed once, also when the turn's last save failed and it was resumed`() = runTest {
        assertEquals(Triple(listOf(ToolCallOutcome.Completed), emptyList(), 1), plainCall(throwing = false) { "booked" })
    }

    @Test
    fun `a call to a plain tool that threw is streamed once, also when the turn's last save failed and it was resumed`() = runTest {
        assertEquals(Triple(listOf(ToolCallOutcome.Failed), emptyList(), 1), plainCall(throwing = true) { throw ToolException("book", "sold out") })
    }

    @Test
    fun `a refused call to a child agent is streamed once, also when the turn's last save failed and it was resumed`() = runTest {
        var around: suspend (ToolCallRequest, suspend () -> ToolResult) -> ToolResult = { _, handler -> handler() }
        val agent = delegating { request, handler -> around(request, handler) }
        val (beforeApproval, waiting) = streamed(agent.streamTurn("go", "r1", owner = owner))
        assertIs<Turn.AwaitingApproval>(waiting)

        around = { _, _ -> throw LimitExceededException("one task a day") }
        store.saveRun = { runId, status, save -> if (runId == "r1" && status == RunStatus.Finished) throw IOException("reset") else save() }
        val (refused, failure) = streamed(agent.streamResume("r1", owner))
        assertIs<LimitExceededException>(failure)

        store.saveRun = { _, _, save -> save() }
        val (again, end) = streamed(agent.streamResume("r1", owner))
        assertIs<Turn.Completed>(end)

        assertEquals(listOf(ToolCallOutcome.Rejected), beforeApproval + refused + again)
    }
}
