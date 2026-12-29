@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolRefusedBy
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** `onToolRefused`: which refused calls a listener is told of, each once, and which it is not. */
class ListenerRefusalTest {
    @Serializable
    private data class Room(val id: String)

    private class SetClock(var now: Instant = Instant.parse("2026-01-05T09:00:00Z")) : Clock() {
        override fun instant(): Instant = now
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    private val clock = SetClock()
    private val store = InMemoryExecutionStore(clock = clock)
    private val owner = TurnOwner("alice", "acme")
    private val refused = CopyOnWriteArrayList<Pair<String, ToolRefusedBy>>()
    private val called = CopyOnWriteArrayList<ToolCallOutcome>()

    private val listener = object : AgentListener<Unit> {
        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
            called += call.outcome
        }

        override suspend fun onToolRefused(refusal: ToolRefusalRecord, context: Unit) {
            assertEquals("book", refusal.name)
            refused += refusal.toolCallId to refusal.by
        }
    }

    private fun book(id: String): FakeStep = FakeStep.ToolCallStep(id = id, name = "book", arguments = buildJsonObject { put("id", "room-of-$id") })

    private fun agent(
        vararg steps: FakeStep,
        allow: suspend () -> ToolDecision = { ToolDecision.Allow },
        asks: Boolean = false,
        limit: Long? = null,
        restrict: ToolDecision? = null,
        strict: Boolean = false,
        middleware: List<AgentMiddleware<Unit>> = listOf(listenerMiddleware(listener)),
        handler: suspend () -> String = { "booked" },
    ): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(*steps)
        executionStore = store
        throwOnToolError = strict
        restrict?.let { restrictTools("house rule") { _, _ -> it } }
        tools {
            writeTool<Room>(
                "book", "Books a room.",
                allow = { _, _ -> allow() },
                idempotencyKey = { room, _ -> "book:${room.id}" },
                approval = if (!asks) null else requireApproval(
                    principal = { _, _ -> "alice" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { room, _ -> room.id },
                    approvers = { _, by -> by == "bob" },
                    expiresIn = 30.minutes,
                ),
                limits = listOfNotNull(limit?.let { max -> limitTotal(max, key = { _, _ -> "rooms" }, amount = { _, _ -> 1 }) }),
            ) { _, _, _ -> handler() }
        }
        middleware { middleware.forEach { use(it) } }
    }

    @Test
    fun `a call that a check denied is told once and onToolCall is not called`() = runTest {
        val denied = ToolDecision.Deny("not in your city")
        agent(book("c1"), FakeStep.reply("sorry"), allow = { denied }).invoke("go")
        agent(book("c2"), FakeStep.reply("sorry"), allow = { error("the directory is down") }).invoke("go")
        agent(book("c3"), FakeStep.reply("sorry"), restrict = denied).invoke("go")
        assertFailsWith<ToolDeniedException> { agent(book("c4"), allow = { denied }, strict = true).invoke("go") }

        assertEquals(listOf("c1", "c2", "c3", "c4").map { it to ToolRefusedBy.Check }, refused.toList())
        assertEquals(emptyList(), called.toList())
    }

    @Test
    fun `a call that a person rejected is told once although a later resume reads it back`() = runTest {
        val agent = agent(FakeStep.toolCalls(book("c1"), book("c2")), FakeStep.reply("done"), asks = true)
        val (first, second) = assertIs<Turn.AwaitingApproval>(agent.start("go", "r1", owner = owner)).approvals
        assertEquals(emptyList(), refused.toList())

        assertIs<Turn.AwaitingApproval>(agent.resume("r1", owner, ApprovalDecision.reject(first.approvalId, by = "bob", message = "too small")))
        assertIs<Turn.Completed>(agent.resume("r1", owner, ApprovalDecision.approve(second.approvalId, by = "bob")))

        assertEquals(listOf("c1" to ToolRefusedBy.Approval), refused.toList())
        assertEquals(listOf(ToolCallOutcome.Completed), called.toList())
    }

    @Test
    fun `a call whose approval expired is told once`() = runTest {
        val agent = agent(book("c1"), FakeStep.reply("done"), asks = true)
        assertIs<Turn.AwaitingApproval>(agent.start("go", "r1", owner = owner))
        clock.now = clock.now.plusSeconds(3600)

        assertIs<Turn.Completed>(agent.resume("r1", owner))

        assertEquals(listOf("c1" to ToolRefusedBy.Approval), refused.toList())
        assertEquals(emptyList(), called.toList())
    }

    @Test
    fun `a call over a limit over every run is told once`() = runTest {
        val agent = agent(book("c1"), book("c2"), FakeStep.reply("done"), limit = 1)
        assertIs<Turn.Completed>(agent.start("go", "r1", owner = owner))

        assertEquals(listOf("c2" to ToolRefusedBy.Limit), refused.toList())
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected), called.toList())
    }

    @Test
    fun `a call over the tool call limit of a run is told once wherever the listener stands`() = runTest {
        for (outside in listOf(true, false)) {
            refused.clear()
            called.clear()
            val both = listOf(listenerMiddleware(listener), toolCallLimitMiddleware<Unit>(1))
            val agent = agent(book("c1"), book("c2"), middleware = if (outside) both else both.reversed())
            assertFailsWith<LimitExceededException> { agent.invoke("go") }

            assertEquals(listOf("c2" to ToolRefusedBy.Limit), refused.toList(), "outside: $outside")
            val heard = listOfNotNull(ToolCallOutcome.Completed, ToolCallOutcome.Rejected.takeIf { outside })
            assertEquals(heard, called.toList(), "outside: $outside")
        }
    }

    @Test
    fun `a call that ran, or that no check, person or limit refused, is not told`() = runTest {
        val refusing = object : AgentMiddleware<Unit> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = throw ToolDeniedException(request.name, "closed on Mondays")
        }
        agent(book("c1"), FakeStep.reply("done")).invoke("go")
        agent(book("c2"), FakeStep.reply("done"), handler = { throw ToolDeniedException("book", "no such room") }).invoke("go")
        agent(FakeStep.toolCall("cancel"), FakeStep.toolCall("book"), FakeStep.reply("done")).invoke("go")
        assertFailsWith<ToolDeniedException> {
            agent(book("c3"), middleware = listOf(listenerMiddleware(listener), refusing)).invoke("go")
        }

        assertEquals(emptyList(), refused.toList())
    }

    @Test
    fun `a listener that throws at a refusal does not change the run`() = runTest {
        val reported = mutableListOf<String>()
        val throwing = object : AgentListener<Unit> {
            override suspend fun onToolRefused(refusal: ToolRefusalRecord, context: Unit): Unit = error("the audit log is full")
        }
        val agent = agent(
            book("c1"), FakeStep.reply("sorry"), allow = { ToolDecision.Deny("no") },
            middleware = listOf(listenerMiddleware(throwing, onListenerError = { reported += it.message.orEmpty() })),
        )

        assertEquals("sorry", agent.invoke("go").text)
        assertEquals(listOf("the audit log is full"), reported)
    }

    @Test
    fun `ToolRefusalRecord compares by value over every field`() {
        fun record(runId: String = "run-1", name: String = "book", toolCallId: String = "c1", by: ToolRefusedBy = ToolRefusedBy.Check) =
            ToolRefusalRecord(runId, name, toolCallId, by)
        assertValueContract(
            record(),
            same = record(),
            variants = mapOf(
                "runId" to record(runId = "run-2"),
                "name" to record(name = "other"),
                "toolCallId" to record(toolCallId = "c2"),
                "by" to record(by = ToolRefusedBy.Limit),
            ),
        )
    }
}
