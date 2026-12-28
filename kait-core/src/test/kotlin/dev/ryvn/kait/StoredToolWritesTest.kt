@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.toolWrites
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the steps of a stored run say of the writes it made. */
class StoredToolWritesTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private fun yes(id: String) = ApprovalDecision.approve(id, by = "manager-bob")

    private fun no(id: String) = ApprovalDecision.reject(id, by = "manager-bob", message = "No.")

    private suspend fun start(agent: Agent<Customer>): Turn = agent.start("Book it", alice, "r1", owner = aliceOwner)

    private suspend fun resume(agent: Agent<Customer>, vararg decisions: ApprovalDecision): Turn =
        agent.resume("r1", alice, aliceOwner, *decisions)

    private suspend fun pausedOn(agent: Agent<Customer>): List<String> =
        assertIs<Turn.AwaitingApproval>(start(agent)).approvals.map { it.approvalId }

    /** The writes the store lists, without what each returned, which `ToolContentRunTest` checks. */
    private suspend fun writes(runId: String = "r1"): List<RunToolCall> =
        store.loadRun(runId)!!.toolWrites().map { it.withContent(null) }

    /** A write of run r1 as the list has it; one that is unknown began at ten o'clock and has the lease of an agent's plain write. */
    private fun write(at: String, key: String?, outcome: ToolCallOutcome = ToolCallOutcome.Completed, called: Boolean = true, tool: String = "add_note") =
        RunToolCall("r1", StepKey("tool-call:$at", 0), tool, writes = true, outcome, called).withIdempotencyKey(key).withUnknown(
            key?.takeIf { outcome == ToolCallOutcome.Unknown }?.let { WriteOutcome.Unknown(it, UnknownWhy.NoCheck, at("10:00"), at("10:00").plusSeconds(150)) },
        )

    @Test
    fun `the steps of a stored run say which writes it made and how each ended`() = runBlocking {
        desk.onNote = { if (it == "lost") throw IOException("dropped") else throw ToolException("add_note", "locked") }
        val script = TurnScript(calls(search("c0"), book("c1"), book("c2", hotel = "hotel-2")), calls(note("c3", "locked")), calls(note("c4", "lost")))
        fun agent() = desk.agent(script.model(), store)
        val (first, second) = pausedOn(agent())
        assertEquals(emptyList(), writes(), "nothing was started yet")
        assertFailsWith<ExecutionConflictException> { resume(agent(), yes(first), no(second)) }

        val made = writes()

        assertEquals(
            setOf(
                write("0:1", "book:alice:hotel-1:200", tool = "create_booking"),
                write("0:2", null, ToolCallOutcome.Rejected, called = false, tool = "create_booking"),
                write("1:0", "note:alice:locked", ToolCallOutcome.Failed),
                write("2:0", "note:alice:lost", ToolCallOutcome.Unknown),
            ),
            made.toSet(),
        )
        assertEquals(4, made.size)
        assertEquals(store.loadRun("r1")!!.steps.map { it.step }, made.map { it.step }, "in the order of the steps")
    }

    @Test
    fun `a step that is no tool call is no write, and a refused one whose tool nobody recorded is not guessed`() = runBlocking {
        fun refused(vararg more: Pair<String, String>) = buildJsonObject {
            put("v", 1)
            put("outcome", "rejected")
            put("text", "Error: tool call denied")
            more.forEach { (key, value) -> put(key, value) }
        }
        var v = store.saveRun("r1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        v = store.failStep("r1", StepKey("before", 0), refused(), v)
        v = store.failStep("r1", StepKey("since", 0), refused("tool" to "pay"), v)
        val asked = StepKey("asked", 0)
        v = store.requestApproval("r1", "ap-1", ApprovalBinding("r1", asked, "refund", "hash", "alice", "acme", "1"), at("10:30"), v)
        v = store.failStep("r1", asked, refused(), v)
        v = store.completeStep("r1", StepKey("own", 1), buildJsonObject { put("tool", "hammer") }, v)
        store.completeStep("r1", StepKey("other", 1), JsonPrimitive("mine"), v)

        val made = writes()

        assertEquals(listOf("since" to "pay", "asked" to "refund"), made.map { it.step.id to it.toolName })
        assertTrue(made.all { it.outcome == ToolCallOutcome.Rejected && !it.handlerCalled && it.idempotencyKey == null })
    }

    @Test
    fun `an unknown write is read as what it was reconciled to, by the step the list names`() = runBlocking {
        desk.onNote = { throw IOException("dropped") }
        assertFailsWith<ExecutionConflictException> { start(desk.agent(TurnScript(calls(note("c1", "one"))).model(), store)) }
        val unknown = writes().single()
        assertEquals(write("0:0", "note:alice:one", ToolCallOutcome.Unknown), unknown)

        store.reconcileCompleted(unknown.runId, unknown.step, "noted")

        assertEquals(listOf(unknown.withOutcome(ToolCallOutcome.Completed)), writes())
    }

    @Test
    fun `a write called after approval in a run scope is in the list, and the scope's other steps are not`() = runBlocking {
        suspend fun call(): ApprovalCall = desk.agent(TurnScript().model(), store).runScope(store, "r1", alice) {
            durableStep<String>("quote", 1, boundTo = "hotel-1") { "200" }
            callAfterApproval("book", 1, "create_booking", bookingArguments("hotel-1", 200), "alice", "acme", "quote@200", at("10:30"))
        }
        val waiting = assertIs<ApprovalCall.Waiting>(call())
        store.decideApproval("r1", waiting.approval.approvalId, true, "manager-bob")
        assertIs<ApprovalCall.Done>(call())

        assertEquals(
            listOf(
                RunToolCall("r1", StepKey("book", 1), "create_booking", writes = true, ToolCallOutcome.Completed, handlerCalled = true)
                    .withIdempotencyKey("book:alice:hotel-1:200"),
            ),
            writes(),
        )
    }

    @Test
    fun `the writes of a child agent are in the child's run, not in its parent's`() = runBlocking {
        val shop = Shop()

        assertIs<Turn.Completed>(start(shop.parent(store, shop.child(store))))

        assertEquals(emptyList(), writes())
        assertEquals(listOf("reserve" to ToolCallOutcome.Completed), writes(childRunId("r1", 0, 0)).map { it.toolName to it.outcome })
    }
}
