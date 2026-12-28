@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A resumed step reads what each of its calls already did before it asks anything about the call: the tool's check, the
 * agent's restrictions, the binding and the declaration of now decide only about a call that has not started.
 */
class TurnResumeOrderTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val ops = CopyOnWriteArrayList<String>()
    private val alice = Customer("alice")
    private val step = StepKey("tool-call:0:0", 0)

    private enum class Kind { Approved, Plain, Unasked }

    /** How the agent that resumes differs from the one that stopped. */
    private enum class Change { AllowDenies, AllowThrows, RestrictionDenies, ConditionThrows, Principal, Tenant, Gone, OtherDeclaration }

    private fun agent(kind: Kind, script: TurnScript, on: ExecutionStore = store, change: Change? = null): Agent<Customer> = createAgent<Customer> {
        model = script.model()
        executionStore = on
        restrictTools("desk") { _, _ ->
            if (change == Change.RestrictionDenies) ToolDecision.Deny("the desk is closed") else ToolDecision.Allow
        }
        if (change == Change.Gone) return@createAgent
        val check: suspend (BookingRequest, Customer) -> ToolDecision = { _, _ ->
            when (change) {
                Change.AllowDenies -> ToolDecision.Deny("the desk is closed")
                Change.AllowThrows -> throw IllegalStateException("the desk is closed")
                else -> ToolDecision.Allow
            }
        }
        val run: suspend (BookingRequest, Customer, String) -> String = { request, _, _ ->
            ops += request.hotel
            "booked ${request.hotel}"
        }
        val describe = if (change == Change.OtherDeclaration) "extra" else null
        tools {
            val approval = requireApproval<BookingRequest>(
                principal = { _, customer -> if (change == Change.Principal) "${customer.principal}-2" else customer.principal },
                tenant = { _, _ -> if (change == Change.Tenant) "globex" else "acme" },
                domainVersion = { _, _ -> "quote@1" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
                lease = 2.minutes,
                onlyWhen = when {
                    kind == Kind.Approved && change != Change.ConditionThrows -> { _, _ -> true }
                    change == Change.ConditionThrows -> { _, _ -> throw IllegalStateException("no limit for this customer") }
                    else -> { _, _ -> false }
                },
            )
            if (describe != null) {
                writeTool<TurnNote>(
                    "create_booking", "Book a hotel", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite,
                ) { _, _, _ -> "booked otherwise".also { ops += it } }
            } else if (kind == Kind.Plain) {
                writeTool<BookingRequest>("create_booking", "Book a hotel", allow = check, idempotencyKey = { _, _ -> "book" }, handler = run)
            } else {
                writeTool<BookingRequest>(
                    "create_booking", "Book a hotel", allow = check, idempotencyKey = { _, _ -> "book" }, approval = approval, handler = run,
                )
            }
        }
    }

    /** Fails [at] a point as a process that died there: once the start, or the end, of the write was stored. */
    private class DyingStore(private val kept: InMemoryExecutionStore, private val at: String) : RunLeases by kept {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            if (at == "before") throw IllegalStateException("died")
            return kept.startStep(runId, step, intent, expectedVersion).also { if (at == "started") throw IllegalStateException("died") }
        }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            kept.completeStep(runId, step, result, expectedVersion)
            throw IllegalStateException("died")
        }
    }

    /** Stops turn [runId] of one booking at [point]: before its write started, once it started, or once it completed. */
    private suspend fun stoppedAt(point: String, kind: Kind, script: TurnScript, runId: String) {
        val dying = DyingStore(store, point)
        if (kind == Kind.Approved) {
            val paused = assertIs<Turn.AwaitingApproval>(agent(kind, script).start("Book it", alice, runId, owner = aliceOwner))
            store.decideApproval(runId, paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
            assertFailsWith<IllegalStateException> { agent(kind, script, dying).resume(runId, alice, aliceOwner) }
        } else {
            assertFailsWith<IllegalStateException> { agent(kind, script, dying).start("Book it", alice, runId, owner = aliceOwner) }
        }
    }

    private fun output(turn: Turn.Completed): Message.ToolOutput = turn.result.messages.filterIsInstance<Message.ToolOutput>().single()

    private fun matrix(): List<Pair<Kind, Change>> = Kind.entries.flatMap { kind -> Change.entries.map { kind to it } }

    @Test
    fun `a write that completed is told by its record whatever the resuming agent would say of the call`() = runBlocking {
        for ((kind, change) in matrix()) {
            val runId = "$kind-$change"
            clock.set(at("10:00"))
            ops.clear()
            val script = TurnScript(calls(book("c1")))
            stoppedAt("completed", kind, script, runId)
            assertIs<StepRecord.Completed>(store.loadRun(runId)!!.stepRecord(step), runId)

            val done = assertIs<Turn.Completed>(
                runCatching { agent(kind, script, change = change).resume(runId, alice, aliceOwner) }.getOrElse { throw AssertionError(runId, it) },
            )

            assertEquals("booked hotel-1", output(done).text, runId)
            assertEquals(false, output(done).isError, runId)
            assertEquals(listOf("hotel-1"), ops, runId)
        }
    }

    @Test
    fun `a write that started without an end is running or unknown whatever the resuming agent would say of the call`() = runBlocking {
        for ((kind, change) in matrix()) {
            val runId = "$kind-$change"
            clock.set(at("10:00"))
            val script = TurnScript(calls(book("c1")))
            stoppedAt("started", kind, script, runId)

            val running = runCatching { agent(kind, script, change = change).resume(runId, alice, aliceOwner) }.exceptionOrNull()
            clock.set(at("10:20"))
            val unknown = runCatching { agent(kind, script, change = change).resume(runId, alice, aliceOwner) }.exceptionOrNull()

            assertEquals(ExecutionConflictReason.StepRunning, assertIs<ExecutionConflictException>(running, "$runId: $running").reason, runId)
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(unknown, "$runId: $unknown").reason, runId)
            assertEquals(1, script.requests.size, "$runId: the model was asked over an unknown write")
            store.reconcileCompleted(runId, step, "booked by hand")
            assertEquals("booked by hand", output(assertIs<Turn.Completed>(agent(kind, script, change = change).resume(runId, alice, aliceOwner))).text)
        }
        assertEquals(emptyList(), ops)
    }

    @Test
    fun `a write that has not started is still decided by the agent that resumes it`() = runBlocking {
        for ((kind, change) in matrix()) {
            val runId = "$kind-$change"
            ops.clear()
            val script = TurnScript(calls(book("c1")))
            stoppedAt("before", kind, script, runId)
            assertEquals(null, store.loadRun(runId)!!.stepRecord(step))

            val ended = runCatching { agent(kind, script, change = change).resume(runId, alice, aliceOwner) }

            when (change) {
                Change.AllowDenies, Change.AllowThrows, Change.RestrictionDenies -> {
                    val told = output(assertIs<Turn.Completed>(ended.getOrThrow()))
                    assertTrue(told.isError && "denied" in told.text, "$runId: ${told.text}")
                    assertEquals(emptyList(), ops, runId)
                }
                Change.Gone, Change.OtherDeclaration -> {
                    assertEquals("KAIT-E221", assertIs<KaitConfigurationException>(ended.exceptionOrNull(), runId).code)
                    assertEquals(emptyList(), ops, runId)
                }
                Change.Principal, Change.Tenant -> if (kind == Kind.Approved) {
                    val refused = assertIs<ExecutionConflictException>(ended.exceptionOrNull(), runId)
                    assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason, runId)
                    assertEquals(emptyList(), ops, runId)
                } else {
                    // A call without a person has no binding, only the turn's owner.
                    assertEquals("booked hotel-1", output(assertIs<Turn.Completed>(ended.getOrThrow())).text, runId)
                }
                // The turn keeps the condition's answer from when the step became known, so it is not asked again.
                Change.ConditionThrows -> assertEquals("booked hotel-1", output(assertIs<Turn.Completed>(ended.getOrThrow())).text, runId)
            }
        }
    }

    @Test
    fun `a call that has not started is refused beside one that is read back`() = runBlocking {
        val script = TurnScript(calls(book("c1"), book("c2", hotel = "hotel-2")))
        val paused = assertIs<Turn.AwaitingApproval>(agent(Kind.Approved, script).start("Book it", alice, "r1", owner = aliceOwner))
        paused.approvals.forEach { store.decideApproval("r1", it.approvalId, approved = true, decidedBy = "manager-bob") }
        assertFailsWith<IllegalStateException> { agent(Kind.Approved, script, DyingStore(store, "completed")).resume("r1", alice, aliceOwner) }

        val moved = assertFailsWith<ExecutionConflictException> { agent(Kind.Approved, script, change = Change.Principal).resume("r1", alice, aliceOwner) }
        val done = assertIs<Turn.Completed>(agent(Kind.Approved, script, change = Change.AllowDenies).resume("r1", alice, aliceOwner))

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, moved.reason)
        assertEquals(StepKey("tool-call:0:1", 0), moved.step)
        val (first, second) = done.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals("booked hotel-1", first.text)
        assertTrue(second.isError && "the desk is closed" in second.text, second.text)
        assertEquals(listOf("hotel-1"), ops)
    }

    @Test
    fun `a record of another call is not read back`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        stoppedAt("completed", Kind.Plain, script, "r1")
        val stored = store.loadRun("r1")!!.run
        val calls = stored.state.toString().replace("\"hotel\":\"hotel-1\"", "\"hotel\":\"hotel-9\"")
        store.withRunLease("r1") { store.saveRun("r1", stored.status, Json.parseToJsonElement(calls), stored.version) }

        val refused = assertFailsWith<ExecutionConflictException> { agent(Kind.Plain, script).resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.ApprovalBindingMismatch, refused.reason)
        assertEquals(listOf("hotel-1"), ops)
    }

    /** Dies at the parent's first save after its child finished, so the parent does not have the child's result. */
    private fun dyingOnceChildFinished(parentId: String): WatchedStore {
        var finished = false
        return WatchedStore(store) { runId, status, state ->
            if (runId == parentId && finished) throw IllegalStateException("died")
            if (runId != parentId && status == RunStatus.Finished && state["phase"]?.jsonPrimitive?.content == "finished") finished = true
        }
    }

    private fun refusals(): List<Pair<String, Pair<suspend (String, Customer) -> ToolDecision, AgentBuilder<Customer>.() -> Unit>>> = listOf(
        "allow" to (suspend { _: String, _: Customer -> ToolDecision.Deny("no more delegation") } to {}),
        "restriction" to (
            suspend { _: String, _: Customer -> ToolDecision.Allow } to
                { restrictTools("desk") { _, _ -> ToolDecision.Deny("no more delegation") } }
            ),
    )

    @Test
    fun `a child that finished is read back by a parent that would refuse the call now`() = runBlocking {
        for ((name, change) in refusals()) {
            val runId = "finished-$name"
            val shop = Shop()
            val dying = dyingOnceChildFinished(runId)
            assertFailsWith<IllegalStateException>(name) { shop.parent(dying, shop.child(dying)).start("Buy a lamp", alice, runId, owner = aliceOwner) }
            assertEquals(listOf("lamp"), shop.reserved, name)

            val done = shop.parent(store, shop.child(store), allow = change.first, configure = change.second).resume(runId, alice, aliceOwner)

            assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(done, name).result.text, name)
            assertEquals(listOf("lamp"), shop.reserved, name)
        }
    }

    @Test
    fun `a child that waits is refused by a parent that refuses the call now`() = runBlocking {
        for ((name, change) in refusals()) {
            val runId = "waits-$name"
            val shop = Shop()
            val paused = assertIs<Turn.AwaitingApproval>(
                shop.parent(store, shop.child(store, approval = true)).start("Buy a lamp", alice, runId, owner = aliceOwner),
            )

            val done = shop.parent(store, shop.child(store, approval = true), allow = change.first, configure = change.second)
                .resume(runId, alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))

            assertTrue("no more delegation" in assertIs<Turn.Completed>(done, name).result.text, name)
            assertEquals(emptyList(), shop.reserved, name)
        }
    }

    @Test
    fun `a child that was never created is refused by a parent that refuses the call now`() = runBlocking {
        for ((name, change) in refusals()) {
            val runId = "never-$name"
            val shop = Shop()
            // The parent's link is saved, and the child is not created.
            val dying = WatchedStore(store) { saved, _, _ -> if (saved != runId) throw IllegalStateException("died") }
            assertFailsWith<IllegalStateException>(name) { shop.parent(dying, shop.child(dying)).start("Buy a lamp", alice, runId, owner = aliceOwner) }

            val done = shop.parent(store, shop.child(store), allow = change.first, configure = change.second).resume(runId, alice, aliceOwner)

            assertTrue("no more delegation" in assertIs<Turn.Completed>(done, name).result.text, name)
            assertEquals(emptyList(), shop.reserved, name)
            assertEquals(0, shop.childRequests.get(), name)
        }
    }
}
