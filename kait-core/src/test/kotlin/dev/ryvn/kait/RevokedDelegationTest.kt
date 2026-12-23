@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What a resumed parent whose own check now refuses the delegation does with a child run that stopped: work the child has
 * not started never starts, and what it did is told as it is recorded.
 */
class RevokedDelegationTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val step = StepKey("tool-call:0:0", 0)
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val shop = Shop()

    /** Reserves the lamp, then the chair, both in one step when [together], then answers. */
    private fun twoItems(together: Boolean = false): ChatModel = FakeModel { request ->
        shop.childRequests.incrementAndGet()
        val left = listOf("lamp", "chair").drop(request.messages.count { it is Message.ToolOutput })
        val calls = left.map { ToolCall("c-$it", "reserve", buildJsonObject { put("item", it) }) }.take(if (together) 2 else 1)
        if (calls.isEmpty()) ModelResponse(Message.Assistant("done")) else callsWithUsage(Usage(5, 2), *calls.toTypedArray())
    }

    private fun allowing(child: Agent<Customer>, over: ExecutionStore = store) = shop.parent(over, child)

    /** The parent whose own check, its `allow` or a restriction, now refuses every delegation. */
    private fun refusing(child: Agent<Customer>, byRestriction: Boolean = false, configure: AgentBuilder<Customer>.() -> Unit = {}): Agent<Customer> {
        val deny: suspend (String, Customer) -> ToolDecision = { _, _ -> ToolDecision.Deny("no more delegation") }
        if (!byRestriction) return shop.parent(store, child, allow = deny, configure = configure)
        return shop.parent(store, child) { restrictTools("desk") { _, _ -> ToolDecision.Deny("no more delegation") } }
    }

    private fun approval(paused: Turn): ApprovalDecision =
        ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(paused).approvals.single().approvalId, by = "manager-bob")

    /** How the delegation ended, which the events, the parent's record and its model must agree on. */
    private suspend fun told(events: List<TurnEvent>): Pair<ToolCallOutcome, String> {
        val finished = events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single { it.name == "stock" }
        val read = assertIs<Turn.Completed>(events.last()).result.messages.filterIsInstance<Message.ToolOutput>().last()
        val recorded = store.runRecord("r1")["events"]!!.jsonArray.map { it.jsonObject }
            .last { it["kind"]!!.jsonPrimitive.content == "tool.moved" }["outcome"]!!.jsonPrimitive.content
        assertEquals(listOf(read.text, read.isError, recorded), listOf(finished.result, finished.isError, finished.outcome.name))
        return finished.outcome to read.text
    }

    @Test
    fun `an approved write of a waiting child does not run once the parent refuses the delegation`() = runBlocking {
        for (byRestriction in listOf(false, true)) {
            val runId = "restriction-$byRestriction"
            val waiting = shop.child(store, approval = true)
            val decision = approval(allowing(waiting).start("Buy", alice, runId, owner = aliceOwner))
            val asked = shop.childRequests.get()

            val done = refusing(waiting, byRestriction).resume(runId, alice, aliceOwner, decision)

            val read = assertIs<Turn.Completed>(done, runId).result.messages.filterIsInstance<Message.ToolOutput>().last()
            assertTrue(read.isError && "no more delegation" in read.text, "$runId: ${read.text}")
            assertEquals(emptyList(), shop.reserved, runId)
            assertEquals(asked, shop.childRequests.get(), runId)
        }
    }

    @Test
    fun `a refused delegation that did nothing is rejected on every surface`() = runBlocking {
        val waiting = shop.child(store, approval = true)
        val decision = approval(allowing(waiting).start("Buy", alice, "r1", owner = aliceOwner))

        val told = told(refusing(waiting).streamResume("r1", alice, aliceOwner, decision).toList())

        assertEquals(ToolCallOutcome.Rejected to "Error: tool call denied: no more delegation", told)
    }

    @Test
    fun `a write that landed before the refusal is named on every surface and the next one does not run`() = runBlocking {
        val buying = shop.child(store, approval = true, model = twoItems())
        val first = approval(allowing(buying).start("Buy", alice, "r1", owner = aliceOwner))
        val second = approval(allowing(buying).resume("r1", alice, aliceOwner, first))
        assertEquals(listOf("lamp"), shop.reserved)

        val (outcome, text) = told(refusing(buying).streamResume("r1", alice, aliceOwner, second).toList())

        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertTrue("no more delegation" in text && "took effect: 'reserve'" in text, text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a parent that throws tool errors names the write that landed before the refusal`() = runBlocking {
        val buying = shop.child(store, approval = true, model = twoItems())
        val first = approval(allowing(buying).start("Buy", alice, "r1", owner = aliceOwner))
        allowing(buying).resume("r1", alice, aliceOwner, first)
        val strict = refusing(buying) { throwOnToolError = true }

        repeat(2) {
            val events = mutableListOf<TurnEvent>()
            val thrown = assertFailsWith<UnknownToolOutcomeException> { strict.streamResume("r1", alice, aliceOwner).collect { events += it } }

            assertTrue("took effect: 'reserve'" in thrown.message!!, thrown.message)
            assertTrue(generateSequence<Throwable>(thrown) { it.cause }.any { it is ToolDeniedException }, "$thrown")
            val outcomes = events.mapNotNull { ((it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished)?.outcome }
            assertTrue(outcomes.all { it == ToolCallOutcome.Unknown }, "$outcomes")
        }
        assertEquals(listOf("lamp"), shop.reserved)
        assertEquals(RunStatus.Waiting, store.loadRun(child)!!.run.status)
    }

    /** Fails as a process that died once the start, or the end, of the first write was stored. */
    private fun dyingAt(started: Boolean): RunLeases = object : RunLeases by store {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            store.startStep(runId, step, intent, expectedVersion).also { check(!started) { "died" } }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
            store.completeStep(runId, step, result, expectedVersion).also { error("died") }
    }

    @Test
    fun `the second write of a step does not run after a refusal, and the first is told once its outcome is known`() = runBlocking {
        for (started in listOf(false, true)) {
            val runId = if (started) "r1" else "completed"
            val dying = dyingAt(started)
            assertFailsWith<IllegalStateException> {
                allowing(shop.child(dying, model = twoItems(together = true)), dying).start("Buy", alice, runId, owner = aliceOwner)
            }
            shop.reserved.clear()
            val later = refusing(shop.child(store, model = twoItems(together = true)))

            if (started) {
                val running = assertFailsWith<ExecutionConflictException> { later.resume(runId, alice, aliceOwner) }
                clock.set(at("23:00"))
                val unknown = assertFailsWith<ExecutionConflictException> { later.resume(runId, alice, aliceOwner) }
                assertEquals(ExecutionConflictReason.StepRunning to child, running.reason to running.runId)
                assertEquals(ExecutionConflictReason.StepOutcomeUnknown to child, unknown.reason to unknown.runId)
                store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
            }
            val done = assertIs<Turn.Completed>(later.resume(runId, alice, aliceOwner), runId)

            val read = done.result.messages.filterIsInstance<Message.ToolOutput>().last().text
            assertTrue("no more delegation" in read && "took effect: 'reserve'" in read, "$runId: $read")
            assertEquals(emptyList(), shop.reserved, runId)
        }
    }

    @Test
    fun `a child whose write landed and that has nothing left to start is read back`() = runBlocking {
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(503, "busy") }
        val buying = shop.child(store)
        assertFailsWith<ProviderException> { allowing(buying).start("Buy", alice, "r1", owner = aliceOwner) }
        shop.onChildModel = {}

        val told = told(refusing(buying).streamResume("r1", alice, aliceOwner).toList())

        assertEquals(ToolCallOutcome.Completed to "reserved the lamp", told)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a child that stopped before its first call is refused`() = runBlocking {
        shop.onChildModel = { throw ProviderException(503, "busy") }
        val buying = shop.child(store)
        assertFailsWith<ProviderException> { allowing(buying).start("Buy", alice, "r1", owner = aliceOwner) }
        shop.onChildModel = {}

        val (outcome, _) = told(refusing(buying).streamResume("r1", alice, aliceOwner).toList())

        assertEquals(ToolCallOutcome.Rejected, outcome)
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `an approved write two agents down does not run once the root refuses the delegation`() = runBlocking {
        val middle = allowing(shop.child(store, approval = true))
        val decision = approval(allowing(middle).start("Buy", alice, "r1", owner = aliceOwner))

        val (outcome, _) = told(refusing(middle).streamResume("r1", alice, aliceOwner, decision).toList())

        assertEquals(ToolCallOutcome.Rejected, outcome)
        assertEquals(emptyList(), shop.reserved)
    }
}
