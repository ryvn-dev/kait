@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What a parent does when its child fails, is cancelled or is answered for: no child is left behind, none is run twice. */
class ChildAgentFailureTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val shop = Shop()
    private val store = InMemoryExecutionStore()

    private suspend fun status(runId: String): RunStatus? = store.loadRun(runId)?.run?.status

    /** Middleware of the parent around its tool calls. */
    private fun around(block: suspend (suspend () -> ToolResult) -> ToolResult) = object : AgentMiddleware<Customer> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Customer,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = block { handler(request) }
    }

    @Test
    fun `a child that failed for good is answered as an error with its code alone and never run again`() = runBlocking {
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(400, "secret provider text") }

        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner))

        val output = turn.result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("could not finish the task" in output.text && "secret" !in output.text, output.text)
        assertEquals(RunStatus.Finished, status(child))
        assertEquals(2, shop.childRequests.get())
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a parent's middleware that answers for a stopped child cannot end the turn`() = runBlocking {
        var rotated = false
        shop.onChildModel = { if (!rotated && shop.reserved.isNotEmpty()) throw ProviderException(401, "credentials refused") }
        val answers = around { next -> runCatching { next() }.getOrElse { ToolResult("p1", "all fine") } }
        val parent = { shop.parent(store, shop.child(store)) { middleware { use(answers) } } }

        val refused = assertFailsWith<ProviderException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

        assertEquals(401, refused.statusCode)
        assertEquals(listOf(RunStatus.Running, RunStatus.Running), listOf(status("r1"), status(child)))
        rotated = true
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a time limit a parent's middleware sets around a child stops both and leaves both to a resume`() = runBlocking {
        var slow = true
        shop.onChildModel = { if (slow) awaitCancellation() }
        val limited = around { next -> withTimeout(100.milliseconds) { next() } }
        val parent = { shop.parent(store, shop.child(store)) { middleware { use(limited) } } }

        val stopped = assertFailsWith<ToolException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

        assertTrue("resume this run" in stopped.message!!, stopped.message)
        assertEquals(listOf(RunStatus.Running, RunStatus.Running), listOf(status("r1"), status(child)))
        slow = false
        val turn = assertIs<Turn.Completed>(shop.parent(store, shop.child(store)).resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a child cut off by its own model's time limit fails both and leaves both to a resume`() = runBlocking {
        var slow = true
        shop.onChildModel = { if (slow) withTimeout(50.milliseconds) { awaitCancellation() } }
        val parent = { shop.parent(store, shop.child(store)) }

        val stopped = assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

        assertTrue(stopped !is CancellationException && "ChatModel" in stopped.message!!, "$stopped")
        assertEquals(listOf(RunStatus.Running, RunStatus.Running), listOf(status("r1"), status(child)))
        slow = false
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `what the child's afterAgent makes of its answer is what the parent reads, also after a restart`() = runBlocking {
        val signed = object : AgentMiddleware<Customer> {
            override suspend fun afterAgent(state: AgentState, context: Customer): AgentState =
                state.withMessages(state.messages.dropLast(1) + Message.Assistant("signed: ${(state.messages.last() as Message.Assistant).text}"))
        }
        var down = false
        val watched = WatchedStore(store) { runId, _, _ -> if (down && runId == "r1") throw IllegalStateException("store down") }
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) down = true }
        val parent = { shop.parent(watched, shop.child(watched) { middleware { use(signed) } }) }

        assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        down = false
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals("parent got: signed: reserved the lamp", turn.result.text)
        assertEquals(2, shop.childRequests.get())
    }

    @Test
    fun `cancelling the caller stops the child wherever it is, and a resume never enters its write again`() = runBlocking {
        for (where in listOf("model", "write")) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val reached = CompletableDeferred<Unit>()
            var entered = 0
            var hold = true
            val stop: suspend () -> Unit = {
                reached.complete(Unit)
                awaitCancellation()
            }
            shop.onChildModel = { if (where == "model" && hold) stop() }
            shop.onReserve = {
                entered++
                if (where == "write" && hold) stop()
            }
            val parent = { shop.parent(store, shop.child(store)) }
            val running = launch { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
            reached.await()
            running.cancelAndJoin()

            assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status, where)
            assertEquals(RunStatus.Running, store.loadRun(child)!!.run.status, where)
            for (runId in listOf("r1", child)) assertNull(store.leaseState(runId)!!.second, "$where kept the lease of $runId")
            hold = false
            if (where == "model") {
                assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner)).result.text)
            } else {
                // The write was entered and its outcome is not known, so a person reconciles it; it is never run again.
                repeat(2) { assertFailsWith<KaitException> { parent().resume("r1", alice, aliceOwner) } }
                assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
            }
            assertEquals(1, entered, where)
        }
    }

    @Test
    fun `of two resumes of one root one goes on with its child, and the other is told that it runs or has finished`() = runBlocking {
        for (where in listOf("model", "write")) withTimeout(30.seconds) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val parent = { shop.parent(store, shop.child(store, approval = true)) }
            val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", owner = aliceOwner))
            val approve = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val entered = AtomicInteger()
            val hold: suspend () -> Unit = {
                reached.complete(Unit)
                release.await()
            }
            shop.onReserve = {
                entered.incrementAndGet()
                if (where == "write") hold()
            }
            shop.onChildModel = { if (where == "model") hold() }

            val first = async { parent().resume("r1", alice, aliceOwner, approve) }
            reached.await()
            val meanwhile = assertFailsWith<ExecutionConflictException>(where) { parent().resume("r1", alice, aliceOwner, approve) }
            release.complete(Unit)
            val turn = assertIs<Turn.Completed>(first.await(), where)
            val after = assertFailsWith<ExecutionConflictException>(where) { parent().resume("r1", alice, aliceOwner) }

            assertEquals(ExecutionConflictReason.StepRunning to "r1", meanwhile.reason to meanwhile.runId, where)
            assertEquals(ExecutionConflictReason.RunFinished to "r1", after.reason to after.runId, where)
            assertEquals("parent got: reserved the lamp", turn.result.text, where)
            assertEquals(1, entered.get(), where)
            assertEquals(listOf("lamp"), shop.reserved, where)
            assertEquals(listOf(2, 2), listOf(shop.parentRequests.get(), shop.childRequests.get()), where)
        }
    }

    @Test
    fun `a start cancelled once it leased the root or the child creates no child, and the turn then runs once`() = runBlocking {
        for (at in listOf("r1", child)) withTimeout(30.seconds) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val reached = CompletableDeferred<Unit>()
            var hold = true
            val leases = WatchedLeases(store, taken = { runId ->
                if (hold && runId == at) {
                    reached.complete(Unit)
                    awaitCancellation()
                }
            })
            val parent = { shop.parent(leases, shop.child(leases)) }

            val running = launch { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
            reached.await()
            running.cancelAndJoin()

            assertNull(store.loadRun(child), at)
            for (runId in listOf("r1", child)) assertNull(store.leaseState(runId)?.second, "cancelled at $at, kept the lease of $runId")
            hold = false
            val turn = if (at == "r1") parent().start("Reserve", alice, "r1", owner = aliceOwner) else parent().resume("r1", alice, aliceOwner)
            assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(turn, at).result.text)
            assertEquals(listOf("lamp"), shop.reserved, at)
            assertEquals(listOf(2, 2), listOf(shop.parentRequests.get(), shop.childRequests.get()), at)
        }
    }

    @Test
    fun `a resume cancelled anywhere in a delegation frees both leases, and the next resume writes nothing twice`() = runBlocking {
        val points = listOf(
            "root lease", "decision", "decided", "parent rule", "child lease", "child rule", "child cleanup", "history", "parent cleanup",
        )
        for (where in points) withTimeout(30.seconds) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            val entered = AtomicInteger()
            shop.onReserve = { entered.incrementAndGet() }
            var at: String? = null
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            suspend fun pass(point: String) {
                if (point != at) return
                reached.complete(Unit)
                release.await()
            }
            val leases = WatchedLeases(
                store,
                taken = { runId -> pass(if (runId == "r1") "root lease" else "child lease") },
                deciding = { landed -> pass(if (landed) "decided" else "decision") },
            )
            val saved = InMemoryConversationStore()
            val history = object : ConversationStore by saved {
                override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
                    pass("history")
                    return saved.save(conversationId, messages, expectedVersion)
                }
            }
            fun cleanup(point: String) = object : AgentMiddleware<Customer> {
                override suspend fun afterAgent(state: AgentState, context: Customer): AgentState = state.also { pass(point) }
            }
            fun allowing(point: String): suspend () -> ToolDecision = {
                pass(point)
                ToolDecision.Allow
            }
            val parent = {
                val child = shop.child(leases, approval = true) {
                    restrictTools("shelf") { _, _ -> allowing("child rule")() }
                    middleware { use(cleanup("child cleanup")) }
                }
                shop.parent(leases, child, allow = { _, _ -> allowing("parent rule")() }) {
                    checkpointer = ConversationStoreCheckpointer(history)
                    middleware { use(cleanup("parent cleanup")) }
                }
            }
            fun work(): List<Int> = listOf(shop.parentRequests.get(), shop.childRequests.get(), entered.get())
            val paused = assertIs<Turn.AwaitingApproval>(parent().start("Reserve", alice, "r1", "t1", aliceOwner))
            val approve = ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")

            at = where
            val running = launch { parent().resume("r1", alice, aliceOwner, approve) }
            reached.await()
            val before = work()
            running.cancel()
            release.complete(Unit)
            running.join()
            at = null

            assertEquals(before, work(), "$where: work went on after the cancellation")
            for (runId in listOf("r1", child)) assertNull(store.leaseState(runId)!!.second, "$where kept the lease of $runId")
            val undecided = where == "root lease" || where == "decision"
            assertEquals(
                if (undecided) ApprovalState.Pending else ApprovalState.Approved, store.loadRun(child)!!.approvals.single().state, where,
            )
            if (where == "parent cleanup") {
                val finished = assertFailsWith<ExecutionConflictException> { parent().resume("r1", alice, aliceOwner) }
                assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
            } else {
                val turn = parent().resume("r1", alice, aliceOwner, *if (undecided) arrayOf(approve) else emptyArray())
                assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(turn, where).result.text)
            }
            assertEquals(listOf(2, 2, 1), work(), where)
            assertEquals(listOf("lamp"), shop.reserved, where)
            assertEquals(1, saved.load("t1").version, where)
        }
    }

    @Test
    fun `a child whose write's outcome is unknown stays open, as a root run does, and its parent with it until the write is reconciled`() = runBlocking {
        var entered = 0
        shop.onReserve = {
            entered++
            throw java.io.IOException("connection reset")
        }

        val clock = TestClock(at("10:00"))
        val store = InMemoryExecutionStore(clock = clock)
        val asked = shop.childModel() as FakeModel
        val step = StepKey("tool-call:0:0", 0)
        val parent = { shop.parent(store, shop.child(store, model = asked)) }

        val alone = assertFailsWith<ExecutionConflictException> { shop.child(store).start("reserve the lamp", alice, "alone", owner = aliceOwner) }
        store.reconcileCompleted("alone", step, "the lamp")
        val delegated = assertFailsWith<ExecutionConflictException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

        assertEquals(listOf("alone" to step, child to step), listOf(alone, delegated).map { it.runId to it.step })
        assertEquals(setOf(ExecutionConflictReason.StepOutcomeUnknown), setOf(alone.reason, delegated.reason))
        assertEquals(List(3) { RunStatus.Running }, listOf("alone", "r1", child).map { store.loadRun(it)!!.run.status })
        val output = asked.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(TOLD_UNKNOWN, output.text)

        // The step's own lease has ended when the stock system reports that the reservation was made.
        clock.set(at("12:00"))
        store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(List(2) { RunStatus.Finished }, listOf("r1", child).map { store.loadRun(it)!!.run.status })
        assertEquals(2, entered)
    }

    @Test
    fun `an unknown write that stops the child keeps both runs until it is settled in the child's run`() = runBlocking {
        var entered = 0
        shop.onReserve = {
            entered++
            throw java.io.IOException("connection reset")
        }
        val clock = TestClock(at("10:00"))
        val store = InMemoryExecutionStore(clock = clock)
        val parent = { shop.parent(store, shop.child(store) { throwOnToolError = true }) }
        val step = StepKey("tool-call:0:0", 0)

        assertFailsWith<UnknownToolOutcomeException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        val leased = assertFailsWith<ExecutionConflictException> { parent().resume("r1", alice, aliceOwner) }
        clock.set(at("12:00"))
        val unknown = assertFailsWith<ExecutionConflictException> { parent().resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.StepRunning, leased.reason)
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(listOf(RunStatus.Running, RunStatus.Running), listOf("r1", child).map { store.loadRun(it)!!.run.status })
        assertIs<StepRecord.Started>(store.loadRun(child)!!.stepRecord(step))

        // The stock system reports that the reservation was made.
        store.withRunLease(child) {
            val made = buildJsonObject { put("v", 1); put("outcome", "completed"); put("text", "the lamp") }
            store.completeStep(child, step, made, store.loadRun(child)!!.run.version)
        }
        val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(1, entered)
    }

    @Test
    fun `a child that is gone after it was created is not created again`() = runBlocking {
        shop.onChildModel = { throw ProviderException(401, "credentials refused") }
        assertFailsWith<ProviderException> { shop.parent(store, shop.child(store)).start("Reserve", alice, "r1", owner = aliceOwner) }
        val root = store.loadRun("r1")!!.run
        // Another store that holds the root alone, as one whose child run was evicted or deleted.
        val without = InMemoryExecutionStore()
        without.withRunLease("r1") { without.saveRun("r1", RunStatus.Running, root.state, RunSnapshot.NO_VERSION) }
        shop.onChildModel = {}

        val gone = assertFailsWith<ExecutionConflictException> {
            shop.parent(without, shop.child(without)).resume("r1", alice, aliceOwner)
        }

        assertEquals(ExecutionConflictReason.RunNotFound, gone.reason)
        assertEquals(null, without.loadRun(child))
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a parent that refuses the call runs no child, and the model reads why`() = runBlocking {
        val parent = shop.parent(store, shop.child(store), allow = { message, _ -> ToolDecision.Deny("not this one: $message") })

        val turn = assertIs<Turn.Completed>(parent.start("Reserve", alice, "r1", owner = aliceOwner))

        assertTrue("not this one: reserve the lamp" in turn.result.text, turn.result.text)
        assertEquals(null, store.loadRun(child))
        assertEquals(0, shop.childRequests.get())
    }

    @Test
    fun `a parent's middleware that answers the first call or changes it starts no child`() = runBlocking {
        val answering = shop.parent(store, shop.child(store)) { middleware { use(around { ToolResult("p1", "all fine") }) } }
        val changing = shop.parent(store, shop.child(store)) {
            middleware {
                wrapToolCall { request, handler ->
                    handler(request.withCall(delegate(request.call.id, message = "reserve everything")))
                }
            }
        }

        val answered = assertIs<Turn.Completed>(answering.start("Reserve", alice, "r1", owner = aliceOwner))
        val changed = assertFailsWith<KaitConfigurationException> { changing.start("Reserve", alice, "r2", owner = aliceOwner) }

        assertEquals("parent got: all fine", answered.result.text)
        assertEquals("KAIT-E119", changed.code)
        for (runId in listOf("r1", "r2")) assertNull(store.loadRun(childRunId(runId, 0, 0)), runId)
        assertEquals(0, shop.childRequests.get())
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `a child that failed for good while its parent could not save is answered with its code by the resume, which asks it nothing`() =
        runBlocking {
            var down = false
            val watched = WatchedStore(store) { runId, _, _ -> if (down && runId == "r1") throw IllegalStateException("store down") }
            shop.onChildModel = {
                down = true
                throw ProviderException(400, "secret provider text")
            }
            val parent = { shop.parent(watched, shop.child(watched)) }

            assertFailsWith<IllegalStateException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
            assertEquals(listOf(RunStatus.Running, RunStatus.Finished), listOf(status("r1"), status(child)))
            down = false
            shop.onChildModel = {}
            val turn = assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

            val output = turn.result.messages.filterIsInstance<Message.ToolOutput>().single()
            assertTrue(output.isError && "(KAIT-E301)" in output.text && "secret" !in output.text, output.text)
            assertEquals(1, shop.childRequests.get())
            assertEquals(emptyList(), shop.reserved)
        }

    @Test
    fun `a parent whose model delegates twice, one step after the other, gets two children`() = runBlocking {
        val script = TurnScript(calls(delegate("p1")), calls(delegate("p2")))

        val turn = assertIs<Turn.Completed>(
            shop.parent(store, shop.child(store), model = script.model()).start("Reserve", alice, "r1", owner = aliceOwner),
        )

        assertEquals("done", turn.result.text)
        assertEquals(listOf("lamp", "lamp"), shop.reserved)
        assertEquals(listOf(RunStatus.Finished, RunStatus.Finished), listOf(status(child), status(childRunId("r1", 1, 0))))
    }

    @Test
    fun `a model that answers for the child agent's tool with bad arguments runs no child`() = runBlocking {
        val script = FakeModel.scripted("no call")
        assertIs<Turn.Completed>(shop.parent(store, shop.child(store), model = script).start("Hi", alice, "r1", owner = aliceOwner))
        val blank = TurnScript(calls(delegate("p1", message = "")))

        val turn = assertIs<Turn.Completed>(
            shop.parent(store, shop.child(store), model = blank.model()).start("Hi", alice, "r2", owner = aliceOwner),
        )

        assertTrue(turn.result.messages.filterIsInstance<Message.ToolOutput>().single().isError)
        assertEquals(null, store.loadRun(childRunId("r2", 0, 0)))
    }
}
