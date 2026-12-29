@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.KaitRuntime
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A turn that hands its step to a child agent: one child run per call, its write run once, whatever stops it. */
class ChildAgentTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)

    @Test
    fun `a parent hands one task to a child agent and answers with its result`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = shop.parent(store, shop.child(store))

        val turn = assertIs<Turn.Completed>(parent.start("Reserve the lamp", alice, "r1", owner = aliceOwner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
        assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status)
        // The parent counts what the child spent: two parent and two child model calls.
        assertEquals(30, turn.result.usage.inputTokens)
        assertEquals(6, turn.result.usage.outputTokens)
        assertEquals(4, turn.result.providerAttempts)
        assertEquals(finishedTurnFields, store.loadRun("r1")!!.run.state.jsonObject.keys)
    }

    @Test
    fun `a crash after any write of a delegation never runs the child's write twice`() = runBlocking {
        val uncut = CutStore(InMemoryExecutionStore())
        val reference = Shop()
        val answer = assertIs<Turn.Completed>(reference.parent(uncut, reference.child(uncut)).start("Reserve", alice, "r1", owner = aliceOwner))
        val total = uncut.writes.get()
        assertTrue(total > 8, "the delegation writes the parent, the link, the child and its write: $total writes")

        for (cut in 1..total) {
            val shop = Shop()
            val store = CutStore(InMemoryExecutionStore())
            val handlerEntries = java.util.concurrent.atomic.AtomicInteger()
            shop.onReserve = { handlerEntries.incrementAndGet() }
            store.cutAt = cut
            val first = launch(start = CoroutineStart.LAZY) {
                shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner)
            }
            store.job = first
            first.start()
            first.join()
            store.cutAt = 0

            var ended: Turn? = null
            var stuck: ExecutionConflictException? = null
            if (store.loadRun("r1")?.run?.status != RunStatus.Finished) {
                try {
                    ended = shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner)
                } catch (e: ExecutionConflictException) {
                    stuck = e
                }
            }

            assertTrue(handlerEntries.get() <= 1, "cut $cut entered the reservation ${handlerEntries.get()} times")
            assertTrue(shop.reserved.size <= 1, "cut $cut reserved ${shop.reserved}")
            if (stuck != null) {
                // Cut between the write's start and its handler: its outcome is unknown, so it is never run again.
                assertTrue(
                    stuck.reason == ExecutionConflictReason.StepRunning || stuck.reason == ExecutionConflictReason.StepOutcomeUnknown,
                    "cut $cut: ${stuck.reason}",
                )
                assertEquals(emptyList(), shop.reserved, "cut $cut")
                continue
            }
            assertEquals(listOf("lamp"), shop.reserved, "cut $cut")
            assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status, "cut $cut")
            assertEquals(RunStatus.Finished, store.loadRun(child)!!.run.status, "cut $cut")
            assertEquals(2, shop.parentRequests.get(), "cut $cut asked the parent's model again")
            assertEquals(2, shop.childRequests.get(), "cut $cut asked the child's model again")
            val completed = ended as? Turn.Completed ?: continue
            assertEquals(answer.result.text, completed.result.text, "cut $cut")
            assertEquals(answer.result.usage.inputTokens, completed.result.usage.inputTokens, "cut $cut charged the child again")
            // An attempt is counted before it is sent, so a cut between the two counts one that was never sent.
            val attempts = answer.result.providerAttempts
            assertTrue(completed.result.providerAttempts in attempts..attempts + 1, "cut $cut: ${completed.result.providerAttempts} attempts")
        }
    }

    @Test
    fun `a parent that lost its run lease cannot settle its child, and the next worker finishes it once`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        // The worker loses the root's lease while its child runs; the child's own lease stays live.
        shop.onReserve = { store.endLease("r1") }

        val stale = assertFailsWith<ExecutionConflictException> {
            shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner)
        }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals(listOf("lamp"), shop.reserved)
        assertNotEquals(RunStatus.Finished, store.loadRun(child)!!.run.status, "a stale parent settled its child")
        shop.onReserve = {}
        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a child's approval is shown and decided once through the root under a stable alias`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = { shop.parent(store, shop.child(store, approval = true)) }

        val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))
        val pending = paused.approvals.single()
        val childApproval = store.loadRun(child)!!.approvals.single()
        assertNotEquals(childApproval.approvalId, pending.approvalId)
        assertEquals("reserve", pending.toolName)
        assertEquals(childApproval.binding, pending.binding)
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        assertEquals(listOf(pending.approvalId), parent().pendingApprovals("r1", aliceOwner).map { it.approvalId })

        // Resumed with nothing decided, the turn pauses again under the same alias.
        val again = assertIs<Turn.AwaitingApproval>(parent().resume("r1", alice, aliceOwner))
        assertEquals(pending.approvalId, again.approvals.single().approvalId)

        // Another owner sees no such turn; the approver rule applies through the root.
        val stranger = assertFailsWith<ExecutionConflictException> {
            parent().decide("r1", TurnOwner("mallory", "acme"), ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        }
        assertEquals(ExecutionConflictReason.RunNotFound, stranger.reason)
        assertEquals(listOf(pending.approvalId), parent().pendingApprovalsFor("r1", pending.approvalId, "manager-bob").map { it.approvalId })
        assertFailsWith<ExecutionConflictException> { parent().pendingApprovalsFor("r1", pending.approvalId, "clerk-eve") }

        parent().decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        parent().decide("r1", aliceOwner, ApprovalDecision.approve(pending.approvalId, by = "manager-bob"))
        val contrary = assertFailsWith<ExecutionConflictException> {
            parent().decide("r1", aliceOwner, ApprovalDecision.reject(pending.approvalId, by = "manager-bob", message = "No."))
        }
        assertEquals(ExecutionConflictReason.ApprovalDecided, contrary.reason)
        assertEquals("r1", contrary.runId)
        assertEquals(pending.approvalId, contrary.approvalId)
        assertFailsWith<KaitConfigurationException> { parent().decide("r1", aliceOwner, ApprovalDecision.approve("no-such-alias", by = "manager-bob")) }

        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a rejection through the root reaches the child's model, and a grandchild's approval goes through two links`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = { shop.parent(store, shop.child(store, approval = true)) }
        val alias = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single().approvalId

        val turn = assertIs<Turn.Completed>(
            parent().resume("r1", alice, aliceOwner, ApprovalDecision.reject(alias, by = "manager-bob", message = "Out of budget.")),
        )
        assertTrue("Out of budget." in turn.result.text, turn.result.text)
        assertEquals(emptyList(), shop.reserved)

        // Three levels: the root's alias names the middle agent's alias, which names the grandchild's approval.
        val nested = Shop()
        val deep = InMemoryExecutionStore()
        val middle = { nested.parent(deep, nested.child(deep, approval = true), model = nested.parentModel()) }
        val root = { nested.parent(deep, middle(), model = nested.parentModel()) }
        val top = assertIs<Turn.AwaitingApproval>(root().start("Reserve", alice, "r1", owner = aliceOwner)).approvals.single()
        val grandchild = childRunId(child, 0, 0)
        assertEquals(1, deep.loadRun(grandchild)!!.approvals.size)
        assertEquals(RunStatus.Waiting, deep.loadRun(child)!!.run.status)

        val done = assertIs<Turn.Completed>(root().resume("r1", alice, aliceOwner, ApprovalDecision.approve(top.approvalId, by = "manager-bob")))
        assertEquals("parent got: parent got: reserved the lamp", done.result.text)
        assertEquals(listOf("lamp"), nested.reserved)
    }

    @Test
    fun `the earlier of the parent's and the child's time limits stops both, and both resume`() = runBlocking {
        for ((parentLimit, childLimit) in listOf(150.milliseconds to 30.seconds, 30.seconds to 150.milliseconds)) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            shop.onChildModel = { awaitCancellation() }

            val stopped = assertFailsWith<KaitTimeoutException> {
                shop.parent(store, shop.child(store, timeout = childLimit), timeout = parentLimit).start("Reserve", alice, "r1", owner = aliceOwner)
            }

            assertEquals(minOf(parentLimit, childLimit), stopped.timeout, "$parentLimit / $childLimit")
            assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
            assertEquals(RunStatus.Running, store.loadRun(child)!!.run.status)
            shop.onChildModel = {}
            val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner))
            assertEquals("parent got: reserved the lamp", turn.result.text)
            assertEquals(listOf("lamp"), shop.reserved)
        }
    }

    @Test
    fun `a provider's 401 keeps the turn, and a resume after new credentials writes nothing twice`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        var rotated = false
        shop.onParentModel = { request ->
            if (!rotated && request.messages.any { it is Message.ToolOutput }) throw ProviderException(401, "invalid api key")
        }

        val refused = assertFailsWith<ProviderException> { shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner) }

        assertEquals(401, refused.statusCode)
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
        rotated = true
        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
        assertEquals(2, shop.childRequests.get())
    }

    @Test
    fun `a delegation is checked where it is built and where it is called`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        fun code(block: () -> Unit): String = assertFailsWith<KaitConfigurationException> { block() }.code

        assertEquals("KAIT-E216", code { shop.parent(InMemoryExecutionStore(), shop.child(store)) })
        assertEquals("KAIT-E216", code { createAgent<Customer> { model = FakeModel.scripted("x"); childAgent("stock", shop.child(store), "d") { _, _ -> ToolDecision.Allow } } })
        val leaseless = object : ExecutionStore by InMemoryExecutionStore() {}
        assertEquals("KAIT-E216", code { shop.parent(leaseless, shop.child(leaseless)) })
        val foreign = KaitRuntime.createAgent { model = FakeModel.scripted("x") }
        assertEquals("KAIT-E219", code { createAgent { model = FakeModel.scripted("x"); childAgent("stock", foreign, "d") { _, _ -> ToolDecision.Allow } } })
        var chain: Agent<Customer> = shop.child(store)
        repeat(8) { chain = shop.parent(store, chain) }
        assertEquals("KAIT-E216", code { shop.parent(store, chain) })

        val parent = shop.parent(store, shop.child(store))
        assertEquals("KAIT-E222", assertFailsWith<KaitConfigurationException> { parent.start("Reserve", alice, "r1", owner = null) }.code)
        assertEquals("KAIT-E135", assertFailsWith<KaitConfigurationException> { parent.invoke("Reserve", alice) }.code)
        assertEquals(emptyList(), shop.reserved)

        // A step that calls the child beside another tool runs none of them, and the model reads why.
        val mixed = TurnScript(calls(delegate("p1"), delegate("p2")))
        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store), model = mixed.model()).start("Reserve", alice, "r2", owner = aliceOwner))
        val refusals = turn.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(2, refusals.size)
        assertTrue(refusals.all { it.isError && "KAIT-E135" in it.text }, refusals.toString())
        val moves = store.runRecord("r2")["events"]!!.jsonArray.map { it.jsonObject }.filter { it["kind"]!!.jsonPrimitive.content == "tool.moved" }
        assertEquals(listOf("Rejected", "Rejected"), moves.map { it["outcome"]!!.jsonPrimitive.content })
        assertEquals(emptyList(), shop.reserved)
        assertEquals(0, shop.childRequests.get())
    }

    @Test
    fun `a run scope's tool port refuses a child agent's tool and creates no child`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = shop.parent(store, shop.child(store))

        val plain = assertFailsWith<KaitConfigurationException> { parent.runScope(alice) { tools.call(delegate("p1"), step = 0, index = 0) } }
        val stored = assertFailsWith<KaitConfigurationException> {
            parent.runScope(store, "s1", alice) { tools.call(delegate("p1"), step = 0, index = 0) }
        }
        val inStep = assertFailsWith<KaitConfigurationException> {
            parent.runScope(store, "s2", alice) { durableStep<String>("ask", 1, boundTo = "p1") { tools.call(delegate("p1"), step = 0, index = 0).text } }
        }

        assertEquals(listOf("KAIT-E135", "KAIT-E135", "KAIT-E135"), listOf(plain.code, stored.code, inStep.code))
        assertNull(store.loadRun(childRunId("s1", 0, 0)))
        assertNull(store.loadRun(childRunId("s2", 0, 0)))
        assertEquals(0, shop.childRequests.get())
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a resume under changed child tools is refused before anything runs`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        assertIs<Turn.AwaitingApproval>(shop.parent(store, shop.child(store, approval = true)).start("Reserve", alice, "r1", owner = aliceOwner))

        val changed = assertFailsWith<KaitConfigurationException> {
            shop.parent(store, shop.child(store, approval = true, extraTool = true)).resume("r1", alice, aliceOwner)
        }

        assertEquals("KAIT-E221", changed.code)
        assertEquals(emptyList(), shop.reserved)
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a streamed delegation ends with one root turn, and a paused one resumes by stream`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val parent = { shop.parent(store, shop.child(store, approval = true)) }

        val first = parent().streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()
        val paused = assertIs<Turn.AwaitingApproval>(first.last())
        assertEquals(1, first.count { it is Turn })
        assertTrue(first.any { (it as? TurnEvent.Progress)?.event.let { e -> e is AgentEvent.ToolStarted && e.name == "stock" } })

        val second = parent().streamResume(
            "r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"),
        ).toList()
        val done = assertIs<Turn.Completed>(second.last())
        assertEquals(1, second.count { it is Turn })
        assertEquals("parent got: reserved the lamp", done.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `the root's record links its child by record id, with no child text, run id or alias`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val alias = assertIs<Turn.AwaitingApproval>(
            shop.parent(store, shop.child(store, approval = true)).start("Reserve", alice, "r1", owner = aliceOwner),
        ).approvals.single().approvalId
        shop.parent(store, shop.child(store, approval = true)).resume("r1", alice, aliceOwner, ApprovalDecision.approve(alias, by = "manager-bob"))

        val record = store.runRecord("r1")
        val events = record["events"]!!.jsonArray.map { it.jsonObject }
        val childRecordId = store.runRecord(child)["recordId"]!!.jsonPrimitive.content
        val linked = events.filter { it["kind"]!!.jsonPrimitive.content == "child.linked" }
        val returned = events.filter { it["kind"]!!.jsonPrimitive.content == "child.returned" }
        assertEquals(1, linked.size)
        assertEquals(1, returned.size)
        for (event in linked + returned) assertEquals(JsonPrimitive(childRecordId), event["childRecordId"])
        val text = record.toString()
        for (secret in listOf(child, "kait:child:", alias, "reserved the lamp", "the lamp")) {
            assertTrue(secret !in text, "the root's record holds '$secret'")
        }
        assertTrue("reserved the lamp" !in store.runRecord(child).toString())
    }

    @Test
    fun `a finished child linked to another message is not read as this call's answer`(): Unit = runBlocking {
        val shop = Shop()
        val old = InMemoryExecutionStore()
        assertIs<Turn.Completed>(shop.parent(old, shop.child(old)).start("Reserve", alice, "r1", owner = aliceOwner))
        // The parent's run is gone and its child's run is still there, as after a deletion by hand.
        val fresh = InMemoryExecutionStore()
        val kept = object : RunLeases by fresh {
            override suspend fun loadRun(runId: String): StoredRun? = fresh.loadRun(runId) ?: if (runId == child) old.loadRun(child) else null
        }
        val again = Shop()

        val refused = assertFailsWith<KaitException> {
            again.parent(kept, again.child(kept), model = again.parentModel(message = "reserve the sofa"))
                .start("Reserve", alice, "r1", owner = aliceOwner)
        }

        assertEquals("KAIT-E221", refused.code)
    }

    @Test
    fun `a child's write does not start once the lease of the run above it ended`(): Unit = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val losing = shop.child(store) {
            middleware {
                wrapToolCall { request, handler ->
                    store.endLease("r1")
                    handler(request)
                }
            }
        }

        assertFailsWith<ExecutionConflictException> { shop.parent(store, losing).start("Reserve", alice, "r1", owner = aliceOwner) }

        assertEquals(emptyList(), shop.reserved, "the child's write ran under a parent that had lost its lease")
    }

    @Test
    fun `a parent linked to a child that was never created creates it once on the resume, for its owner and in no conversation`() = runBlocking {
        val shop = Shop()
        val store = InMemoryExecutionStore()
        val history = ConversationStoreCheckpointer(InMemoryConversationStore())
        val childStates = CopyOnWriteArrayList<JsonObject>()
        var down = true
        val watched = WatchedStore(store) { runId, status, state ->
            if (runId == child && down) throw IllegalStateException("store down")
            if (runId == child && status != RunStatus.Finished) childStates += state
        }
        val parent = { shop.parent(watched, shop.child(watched)) { checkpointer = history } }

        assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", "t1", aliceOwner) }

        val linked = store.loadRun("r1")!!.run.state.jsonObject
        val link = linked.getValue("link").jsonObject
        assertEquals(listOf(JsonPrimitive(child), JsonPrimitive(false)), listOf(link["childId"], link["created"]))
        assertEquals(JsonPrimitive("t1"), linked["conversationId"])
        assertNull(store.loadRun(child))
        assertEquals(0, shop.childRequests.get())

        down = false
        assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals(1, childStates.count { it["phase"] == JsonPrimitive("started") })
        assertEquals(setOf(linked["owner"]), childStates.map { it["owner"] }.toSet())
        assertEquals(setOf<Any?>(JsonNull), childStates.map { it["conversationId"] }.toSet())
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a step that calls a child beside another tool runs neither, and the model that calls it alone then gets it`() = runBlocking {
        for (first in listOf("stock", "add_note")) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val notes = CopyOnWriteArrayList<String>()
            val step = listOf(delegate("p1"), note("n1", "ordered")).sortedByDescending { it.name == first }
            val script = TurnScript(calls(*step.toTypedArray()), calls(delegate("p2")))
            val parent = shop.parent(store, shop.child(store), model = script.model()) {
                tools {
                    writeTool<TurnNote>(
                        "add_note", "Note something", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> note.text },
                    ) { note, _, _ -> "noted".also { notes += note.text } }
                }
            }

            val turn = assertIs<Turn.Completed>(parent.start("Reserve", alice, "r1", owner = aliceOwner))

            val outputs = turn.result.messages.filterIsInstance<Message.ToolOutput>()
            assertEquals(step.map { it.id } + "p2", outputs.map { it.toolCallId })
            for (refused in outputs.take(2)) {
                assertTrue(refused.isError && "KAIT-E135" in refused.text && "Call 'stock' again on its own" in refused.text, refused.text)
            }
            assertEquals("reserved the lamp", outputs.last().text)
            assertEquals(emptyList(), notes)
            assertNull(store.loadRun(child), first)
            assertEquals(RunStatus.Finished, store.loadRun(childRunId("r1", 1, 0))!!.run.status)
            assertEquals(listOf("lamp"), shop.reserved)
        }
    }

    @Test
    fun `after a time limit nothing of either run goes on, and a resume gets the whole limit again`() = runTest {
        // The parent's first request takes a second, so the child's limit begins a second after the parent's.
        val limits = listOf(
            Triple(2.seconds, 30.seconds, 2.seconds), Triple(2.seconds, 1500.milliseconds, 2.seconds), Triple(30.seconds, 2.seconds, 3.seconds),
        )
        for ((parentLimit, childLimit, stopsAfter) in limits) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val asking = CompletableDeferred<Job>()
            shop.onParentModel = { request -> if (request.messages.none { it is Message.ToolOutput }) delay(1.seconds) }
            shop.onChildModel = {
                asking.complete(currentCoroutineContext().job)
                awaitCancellation()
            }
            val parent = { shop.parent(store, shop.child(store, timeout = childLimit), timeout = parentLimit) }
            val began = testScheduler.currentTime

            val stopped = assertFailsWith<KaitTimeoutException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

            assertEquals(stopsAfter.inWholeMilliseconds, testScheduler.currentTime - began, "$parentLimit / $childLimit")
            assertEquals(if (stopsAfter == parentLimit) parentLimit else childLimit, stopped.timeout)
            assertTrue(asking.await().isCompleted, "the child's model call was left running")
            delay(60.seconds)
            assertEquals(listOf(1, 1), listOf(shop.parentRequests.get(), shop.childRequests.get()))

            shop.onChildModel = { delay(700.milliseconds) }
            val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
            assertEquals("parent got: reserved the lamp", turn.result.text)
            assertEquals(listOf("lamp"), shop.reserved)
        }
    }
}
