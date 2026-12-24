@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.KaitRuntime
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishExpiredTurns
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.createAgent as createWrappedAgent
import dev.ryvn.kait.decide
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** What `turnStep` does over one execution store; each store kind runs every case. */
abstract class TurnStepCases {
    @Serializable
    class OrderRef(val order: String)

    /** A clock that stands still until a test moves it. */
    protected class TestClock : Clock() {
        @Volatile
        private var now: Instant = Instant.parse("2026-01-05T09:00:00Z")

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now

        fun advance(minutes: Long) {
            now = now.plus(Duration.ofMinutes(minutes))
        }
    }

    protected val clock = TestClock()

    /** A handle on the one storage of the test, as a process of its own would open. */
    protected abstract fun openStore(): ExecutionStore

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    protected val planId = "plan-1"
    protected val owner = TurnOwner(principal = "ann", tenant = "acme")
    private val system = CountingSystem()
    private val steps = listOf("Charge order 7", "Refund order 3", "Email the customer")

    @BeforeEach
    fun prepare() {
        prepareStorage()
    }

    @AfterEach
    fun dispose() {
        disposeStorage()
    }

    private fun order(id: String) = buildJsonObject { put("order", id) }

    /**
     * A process that runs the plan: a store of its own over the test's storage, and an agent whose charge and email are allowed
     * and whose refund needs a manager. [during] runs in the handler of a write, after it took effect.
     */
    protected inner class Process(
        val store: ExecutionStore = FaultyStore(openStore()),
        maxSteps: Int = 10,
        otherTools: Boolean = false,
        during: suspend (write: String) -> Unit = {},
    ) {
        val faults: FaultyStore get() = store as FaultyStore

        val model: FakeModel = FakeModel.byPrompt(
            "Charge order 7" to listOf(FakeStep.toolCall("charge", order("7")), FakeStep.reply("charged 7")),
            "Refund order 3" to listOf(FakeStep.toolCall("refund", order("3")), FakeStep.reply("refunded 3")),
            "Email the customer" to listOf(FakeStep.toolCall("email", order("3")), FakeStep.reply("emailed")),
            "Say hello" to listOf(FakeStep.reply("hello")),
            "Charge and write to them" to listOf(FakeStep.toolCall("charge", order("7")), FakeStep.toolCall("email", order("3")), FakeStep.reply("done")),
        )

        val agent: SimpleAgent = createAgent {
            model = this@Process.model
            executionStore = store
            maxRetries = 0
            this.maxSteps = maxSteps
            tools {
                for (name in listOf("charge", "email")) {
                    writeTool<OrderRef>(name, "Does $name.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "$name:${it.order}" }) { _, _, key ->
                        system.act(key, "ok").also { during(name) }
                    }
                }
                writeTool<OrderRef>(
                    "refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "refund:${it.order}" },
                    approval = requireApproval(
                        principal = { _, _ -> "ann" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                        approvers = { _, by -> by == "manager" }, expiresIn = 60.minutes,
                    ),
                ) { _, _, key -> system.act(key, "ok").also { during("refund") } }
                if (otherTools) readTool<OrderRef>("look", "Looks at an order.") { "order ${it.order}" }
            }
        }

        /** The plan of [messages], entered once: the first turn that is not completed, null when every step is done. */
        suspend fun enter(messages: List<String> = steps, by: TurnOwner = owner): Turn? = scope {
            for ((index, message) in messages.withIndex()) {
                val turn = turnStep("step-$index", 1, message, by)
                if (turn !is Turn.Completed) return@scope turn
            }
            null
        }

        suspend fun <T> scope(block: suspend KaitRunScope<Unit>.() -> T): T = agent.runScope(store, planId, block = block)

        suspend fun approve(turn: Turn?) {
            val waiting = assertIs<Turn.AwaitingApproval>(turn)
            agent.decide(waiting.runId, owner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "manager"))
        }

        /** What the model was asked for, one entry for each request. */
        val asked: List<String> get() = model.requests.map { request -> steps.firstOrNull { it in request.messages.toString() } ?: "other" }

        /** The changes this process asked its store for, without the events of a run's record. */
        val changes: List<StorePoint> get() = faults.points.filter { it != StorePoint.RunEvent }
    }

    private suspend fun run(id: String): StoredRun? = openStore().loadRun(id)

    protected suspend fun row(step: Int): StepRecord? = run(planId)?.stepRecord(StepKey("step-$step", 1))

    /** The run that holds the turn of step [step], as the plan's run names it. */
    protected suspend fun turnRun(step: Int): String = assertNotNull(row(step), "step $step has no record").intent!!.jsonObject.getValue("turn").jsonPrimitive.content

    private suspend fun turnRuns(): List<String> = openStore().listRuns(100, null, null, null).map { it.runId }.filter { it.startsWith("kait:child:v1:") }

    /** Records that write [step] of turn [runId] took effect, as an application does that asked the other system. */
    private suspend fun reconcile(runId: String, step: StepKey) {
        val store = openStore() as RunLeases
        store.withRunLease(runId) { store.reconcileCompleted(runId, step, "ok", String.serializer()) }
    }

    private suspend fun events(kind: String): List<JsonObject> = (openStore() as RunRecords).runRecord(planId).getValue("events").jsonArray.map { it.jsonObject }
        .filter { it.getValue("kind").jsonPrimitive.content == kind }

    private suspend inline fun refused(code: String, crossinline call: suspend () -> Unit): KaitConfigurationException =
        assertFailsWith<KaitConfigurationException> { call() }.also { assertEquals(code, it.code, it.message) }

    private suspend inline fun conflict(reason: ExecutionConflictReason, crossinline call: suspend () -> Unit): ExecutionConflictException =
        assertFailsWith<ExecutionConflictException> { call() }.also { assertEquals(reason, it.reason, it.message) }

    // By what is stored.

    @Test
    fun `turn step - stopped after the child run is created - the next entry links and runs it once`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.RunSave, nth = 2) }
        assertFailsWith<ProcessStopped> { first.enter() }
        val created = turnRuns().single()
        assertNull(row(0), "the plan does not name the turn yet")

        assertIs<Turn.AwaitingApproval>(Process().enter())

        assertEquals(created, turnRun(0))
        assertEquals(2, turnRuns().size, "one turn for each of the two steps")
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - stopped after the link - the next entry resumes the same child`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.StepStart) }
        assertFailsWith<ProcessStopped> { first.enter() }
        assertIs<StepRecord.Started>(row(0))
        val linked = turnRun(0)
        assertEquals(emptyList(), system.effects)

        assertIs<Turn.AwaitingApproval>(Process().enter())

        assertEquals(linked, turnRun(0))
        assertIs<StepRecord.Completed>(row(0))
        assertEquals(2, turnRuns().size)
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - stopped while a write of the turn is started - every entry reports that write and runs nothing`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAt(StorePoint.StepEnd) }
        assertFailsWith<ProcessStopped> { first.enter() }
        assertEquals(listOf("charge:7"), system.effects)
        clock.advance(minutes = 15)

        repeat(2) {
            val again = Process()
            val open = conflict(ExecutionConflictReason.StepOutcomeUnknown) { again.enter() }
            assertEquals(turnRun(0), open.runId, "the run whose step has to be reconciled")
            assertEquals(emptyList(), again.asked)
            assertIs<StepRecord.Started>(row(0))
        }
        assertEquals(listOf("Unknown"), events("child.write").map { it.getValue("outcome").jsonPrimitive.content })

        val write = assertIs<StepRecord.Started>(run(turnRun(0))!!.steps.single())
        reconcile(turnRun(0), write.step)
        assertIs<Turn.AwaitingApproval>(Process().enter())

        assertEquals(listOf("charge:7"), system.effects)
        assertEquals(
            listOf("Unknown", "Completed"),
            events("child.write").map { it.getValue("outcome").jsonPrimitive.content },
        )
    }

    @Test
    fun `turn step - stopped after the turn finished - the next entry records the answer without a model call`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.RunFinish) }
        assertFailsWith<ProcessStopped> { first.enter() }
        assertIs<StepRecord.Started>(row(0))

        val again = Process()
        assertNull(again.enter(steps.take(1)))

        assertEquals(emptyList(), again.asked)
        assertEquals("charged 7", assertIs<StepRecord.Completed>(row(0)).result.jsonObject.getValue("text").jsonPrimitive.content)
        assertEquals(listOf(StorePoint.StepEnd), again.changes)
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - stopped after its row ended - the next entry reads the row and loads no child`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.StepEnd, nth = 2) }
        assertFailsWith<ProcessStopped> { first.enter() }
        val loaded = mutableListOf<String>()
        val inner = openStore() as RunLeases
        val watched = object : RunLeases by inner {
            override suspend fun loadRun(runId: String): StoredRun? = inner.loadRun(runId).also { loaded += runId }
        }

        val turn = Process(watched).run { scope { turnStep("step-0", 1, steps[0], owner) } }

        val result = assertIs<Turn.Completed>(turn).result
        assertEquals("charged 7", result.text)
        assertEquals(turnRun(0), turn.runId)
        assertEquals(emptyList(), result.messages, "a turn that is read back has its answer alone")
        assertEquals(Usage(), result.usage)
        assertEquals(setOf(planId), loaded.toSet())
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - its turn waits for a person - every entry returns the same approvals and changes nothing`() = runBlocking<Unit> {
        val first = assertIs<Turn.AwaitingApproval>(Process().enter())

        val again = Process()
        val second = assertIs<Turn.AwaitingApproval>(again.enter())

        assertEquals(first.runId to first.approvals.map { it.approvalId }, second.runId to second.approvals.map { it.approvalId })
        assertEquals(turnRun(1), second.runId)
        assertEquals(emptyList(), again.asked + again.changes)
        assertEquals(RunStatus.Waiting, run(planId)!!.run.status)
        assertEquals(first.approvals.map { it.approvalId }, again.agent.pendingApprovals(second.runId, owner).map { it.approvalId })
    }

    // Plans.

    @Test
    fun `plan of three steps - an approval between entries - each write made once, the same approval id`() = runBlocking<Unit> {
        val waiting = Process().enter()
        assertEquals(listOf("charge:7"), system.effects)

        Process().approve(waiting)
        val second = Process()
        assertNull(second.enter(), "every step is done")

        assertEquals(listOf("charge:7", "refund:3", "email:3"), system.effects)
        assertTrue(steps[0] !in second.asked, "the first step is read from its record: ${second.asked}")
        assertEquals(assertIs<Turn.AwaitingApproval>(waiting).approvals.single().approvalId, run(turnRun(1))!!.approvals.single().approvalId)

        val third = Process()
        assertNull(third.enter())
        assertEquals(emptyList(), third.asked + third.changes)
        assertEquals(3, system.effects.size)
    }

    @Test
    fun `plan - asked from a model again - one kept in a read step goes on, one that is not kept is refused`() = runBlocking<Unit> {
        val answers = ArrayDeque(listOf(steps.take(2), listOf("Refund order 3", "Email the customer")))
        suspend fun Process.kept(): Turn? = scope {
            val plan = readStep<List<String>>("plan", 1, boundTo = "Settle the complaint") { answers.removeFirst() }
            for ((index, message) in plan.withIndex()) {
                val turn = turnStep("step-$index", 1, message, owner)
                if (turn !is Turn.Completed) return@scope turn
            }
            null
        }

        val waiting = Process().kept()
        Process().approve(waiting)
        assertNull(Process().kept())
        assertEquals(listOf("charge:7", "refund:3"), system.effects)

        val before = run(turnRun(0))!!
        val refused = refused("KAIT-E133") { Process().enter(answers.single()) }
        assertTrue("readStep" in refused.message!!, refused.message)
        assertEquals(before.run.version, run(turnRun(0))!!.run.version)
        assertEquals(listOf("charge:7", "refund:3"), system.effects)
    }

    @Test
    fun `a turn step on another agent of the same store runs that agent, whose answer is read back`() = runBlocking<Unit> {
        val process = Process()
        val answering = FakeModel.byPrompt("Say hello" to listOf(FakeStep.reply("hello from the other")))
        val other = createAgent {
            model = answering
            executionStore = process.store
        }

        val texts = List(2) { process.scope { assertIs<Turn.Completed>(turnStep("greet", 1, other, "Say hello", owner)).result.text } }

        assertEquals(List(2) { "hello from the other" }, texts)
        assertEquals(1 to 0, answering.requests.size to process.model.requests.size)
    }

    // What it refuses.

    @Test
    fun `turn step - other message or owner under the same id - E133 and the stored turn is unchanged`() = runBlocking<Unit> {
        Process().enter()
        val before = run(turnRun(1))!!.run

        refused("KAIT-E133") { Process().enter(listOf(steps[0], "Refund order 4")) }
        refused("KAIT-E133") { Process().enter(by = TurnOwner("bob", "acme")) }

        assertEquals(before.version to before.state, run(turnRun(1))!!.run.let { it.version to it.state })
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - an id that another kind of step has - E133`() = runBlocking<Unit> {
        val process = Process()
        process.scope { readStep<String>("look", 1, boundTo = "the order") { "seen" } }
        process.scope { durableStep("pay", 1, boundTo = "order 7") { "paid" } }

        refused("KAIT-E133") { process.scope { turnStep("look", 1, "Say hello", owner) } }
        refused("KAIT-E133") { process.scope { turnStep("pay", 1, "Say hello", owner) } }
        process.scope { turnStep("greet", 1, "Say hello", owner) }
        refused("KAIT-E133") { process.scope { durableStep("greet", 1, boundTo = "order 7") { "again" } } }

        assertEquals(1, turnRuns().size)
    }

    @Test
    fun `turn step - agent with other tools on resume - E221`() = runBlocking<Unit> {
        val waiting = Process().enter()
        refused("KAIT-E221") { Process(otherTools = true).enter() }

        Process().approve(waiting)
        val refused = refused("KAIT-E221") { Process(otherTools = true).enter() }

        assertTrue("step-1" in refused.message!!, refused.message)
        assertEquals(listOf("charge:7"), system.effects)
        assertNull(Process().enter())
    }

    @Test
    fun `turn step - in a read step and in a durable step - refused before any write`() = runBlocking<Unit> {
        val process = Process()
        refused("KAIT-E146") { process.scope { readStep<String>("look", 1, boundTo = "the order") { turnStep("greet", 1, "Say hello", owner); "seen" } } }
        val refused = refused("KAIT-E254") { process.scope { durableStep("pay", 1, boundTo = "order 7") { turnStep("greet", 1, "Say hello", owner); "paid" } } }

        assertTrue("'pay'" in refused.message!! && "'greet'" in refused.message!!, refused.message)
        assertEquals(emptyList(), turnRuns() + process.asked)
    }

    @Test
    fun `turn step - a scope without a store, an agent without that store or of another runtime - refused and nothing ran`() = runBlocking<Unit> {
        val process = Process()
        refused("KAIT-E210") { process.agent.runScope { turnStep("greet", 1, "Say hello", owner) } }
        for (store in listOf(null, InMemoryExecutionStore())) {
            val other = createAgent { model = FakeModel.scripted("never"); executionStore = store }
            refused("KAIT-E220") { process.scope { turnStep("greet", 1, other, "Say hello", owner) } }
        }
        val foreign = KaitRuntime.createWrappedAgent { model = FakeModel.scripted("never"); executionStore = process.store }
        refused("KAIT-E219") { process.scope { turnStep("greet", 1, foreign, "Say hello", owner) } }
        refused("KAIT-E220") { createAgent { model = FakeModel.scripted("never") }.runScope(process.store, planId) { turnStep("greet", 1, "Say hello", owner) } }

        assertEquals(emptyList(), turnRuns() + process.asked)
    }

    @Test
    fun `turn step - child run deleted under a started link - RunNotFound and no second child`() = runBlocking<Unit> {
        Process().enter()
        val gone = turnRun(1)
        val inner = openStore() as RunLeases
        val without = object : RunLeases by inner {
            override suspend fun loadRun(runId: String): StoredRun? = inner.loadRun(runId).takeIf { runId != gone }
        }

        val missing = conflict(ExecutionConflictReason.RunNotFound) { Process(without).enter() }

        assertEquals(gone to StepKey("step-1", 1), missing.runId to missing.step)
        assertTrue(gone in missing.message!! && "step-1" in missing.message!!, missing.message)
        assertEquals(2, turnRuns().size)
        assertEquals(listOf("charge:7"), system.effects)

        without.reconcileCompleted(planId, StepKey("step-1", 1), "refunded by hand", String.serializer())
        assertNull(Process(without).enter(steps.take(2)))
    }

    @Test
    fun `turn step - the sixty-fifth of a run - LimitReached in another process too`() = runBlocking<Unit> {
        val process = Process()
        process.scope { repeat(64) { turnStep("greet-$it", 1, "Say hello", owner) } }
        assertEquals(LimitTotal(used = 64, held = 0), openStore().limitTotal("turnSteps:$planId"))

        for (worker in listOf(process, Process())) {
            val asked = worker.asked.size
            val refused = conflict(ExecutionConflictReason.LimitReached) { worker.scope { turnStep("greet-64", 1, "Say hello", owner) } }
            assertTrue("64" in refused.message!!, refused.message)
            assertEquals(asked, worker.asked.size)
            assertIs<Turn.Completed>(worker.scope { turnStep("greet-63", 1, "Say hello", owner) }, "the steps it has are read as before")
        }
        assertNull(run(planId)!!.stepRecord(StepKey("greet-64", 1)))
    }

    @Test
    fun `turn step - finishRun of the plan while a child waits - refused and names the child`() = runBlocking<Unit> {
        Process().enter()

        val refused = refused("KAIT-E255") { openStore().finishRun(planId) }

        assertTrue(turnRun(1) in refused.message!! && "step-1" in refused.message!! && "stopRun" in refused.message!!, refused.message)
        assertEquals(RunStatus.Waiting, run(planId)!!.run.status)

        openStore().finishRun(planId, evenWithStartedSteps = true)
        assertEquals(RunStatus.Finished to RunStatus.Waiting, run(planId)!!.run.status to run(turnRun(1))!!.run.status)
        clock.advance(minutes = 24 * 60)
        openStore().finishExpiredTurns(1.minutes)
        assertEquals(RunStatus.Finished, run(turnRun(1))!!.run.status, "a turn nobody can go on with is finished once its approval expired")
    }

    @Test
    fun `turn step - finishRun of a plan whose turn is finished - records the step first`() = runBlocking<Unit> {
        val first = Process().apply { faults.stopAfter(StorePoint.RunFinish) }
        assertFailsWith<ProcessStopped> { first.enter() }

        openStore().finishRun(planId)

        assertIs<StepRecord.Completed>(row(0))
        assertNull(Process().enter(steps.take(1)), "a finished run is still read")
    }

    @Test
    fun `turn step - reconciled while its turn is in the store - E255 and nothing is recorded`() = runBlocking<Unit> {
        Process().enter()

        refused("KAIT-E255") { openStore().reconcileCompleted(planId, StepKey("step-1", 1), "refunded", String.serializer()) }
        refused("KAIT-E255") { openStore().reconcileFailed(planId, StepKey("step-1", 1), "not refunded") }

        assertIs<StepRecord.Started>(row(1))
    }

    @Test
    fun `turn step - its turn resumed by its run id - E255 for its owner, not found for another`() = runBlocking<Unit> {
        val process = Process()
        val waiting = assertIs<Turn.AwaitingApproval>(process.enter())
        process.approve(waiting)

        val refused = refused("KAIT-E255") { process.agent.resume(waiting.runId, owner) }
        conflict(ExecutionConflictReason.RunNotFound) { process.agent.resume(waiting.runId, TurnOwner("bob", "acme")) }

        assertTrue(planId in refused.message!! && "decide(" in refused.message!!, refused.message)
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - decide for a finished step - refused and nothing changes`() = runBlocking<Unit> {
        val waiting = Process().enter()
        Process().approve(waiting)
        Process().enter()

        conflict(ExecutionConflictReason.RunFinished) { Process().approve(waiting) }

        assertEquals(listOf("charge:7", "refund:3", "email:3"), system.effects)
    }

    @Test
    fun `turn step - its turn fails for good - the step has failed, names what took effect and runs again only as a new version`() = runBlocking<Unit> {
        val short = Process(maxSteps = 2)
        assertFailsWith<MaxStepsExceededException> { short.enter(listOf("Charge and write to them")) }

        val failed = assertFailsWith<DurableStepFailedException> { short.enter(listOf("Charge and write to them")) }

        assertEquals("KAIT-E127", failed.code)
        assertTrue(turnRun(0) in failed.message!! && "took effect: 'charge'" in failed.message!!, failed.message)
        assertEquals("charge:7", system.effects.first())
        assertIs<Turn.Completed>(Process().scope { turnStep("step-0", 2, "Say hello", owner) })
    }

    // Two workers.

    @Test
    fun `turn step - two workers enter one plan - one runs the step, the other gets StepRunning, one write`() = runBlocking<Unit> {
        val inWrite = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        coroutineScope {
            val late = Process()
            val read = CompletableDeferred<Unit>()
            val first = Process { inWrite.complete(Unit); goOn.await() }
            Process().scope { readStep<String>("plan", 1, boundTo = "the order") { "kept" } }
            // One worker that read the run before the step was started, and one that reads it now.
            val stale = async(Dispatchers.Default) {
                conflict(ExecutionConflictReason.StepRunning) {
                    late.scope {
                        readStep<String>("plan", 1, boundTo = "the order") { "never" }
                        read.complete(Unit)
                        inWrite.await()
                        turnStep("step-0", 1, steps[0], owner)
                    }
                }
            }
            read.await()
            val runs = async(Dispatchers.Default) { first.enter(steps.take(1)) }
            inWrite.await()

            val second = Process()
            assertEquals("step-0", conflict(ExecutionConflictReason.StepRunning) { second.enter() }.step?.id)
            assertEquals("step-0", stale.await().step?.id)
            assertEquals(emptyList(), second.asked + late.asked)
            goOn.complete(Unit)
            assertNull(runs.await())
        }
        assertEquals(listOf("charge:7"), system.effects)
        assertEquals(1, turnRuns().size)
    }

    @Test
    fun `turn step - two workers create the child at once - one create wins`() = runBlocking<Unit> {
        val creating = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val inner = openStore() as RunLeases
        val held = object : RunLeases by inner {
            override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
                if (runId != planId && expectedVersion == RunSnapshot.NO_VERSION) {
                    creating.complete(Unit)
                    goOn.await()
                }
                return inner.saveRun(runId, status, state, expectedVersion)
            }
        }
        coroutineScope {
            val first = async(Dispatchers.Default) { Process(held).enter(steps.take(1)) }
            creating.await()
            conflict(ExecutionConflictReason.StepRunning) { Process().enter() }
            assertEquals(emptyList(), turnRuns())
            goOn.complete(Unit)
            assertNull(first.await())
        }
        assertEquals(1, turnRuns().size)
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `plan under withRunLease - a second worker stops at the door`() = runBlocking<Unit> {
        val inWrite = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        coroutineScope {
            val first = Process { inWrite.complete(Unit); goOn.await() }
            val runs = async(Dispatchers.Default) { (first.store as RunLeases).withRunLease(planId) { first.enter(steps.take(1)) } }
            inWrite.await()
            val second = Process()
            conflict(ExecutionConflictReason.StepRunning) { (second.store as RunLeases).withRunLease(planId) { second.enter() } }
            goOn.complete(Unit)
            assertNull(runs.await())
        }
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `plan under withRunLease - a worker that lost the lease stores nothing`() = runBlocking<Unit> {
        var lost = false
        val inner = openStore() as RunLeases
        val losing = object : RunLeases by inner {
            override suspend fun checkRunLease(runId: String) {
                if (lost && runId == planId) throw ExecutionConflictException(planId, ExecutionConflictReason.StaleVersion)
                inner.checkRunLease(runId)
            }
        }
        val first = Process(losing) { lost = true }

        conflict(ExecutionConflictReason.StaleVersion) { losing.withRunLease(planId) { first.enter() } }

        assertIs<StepRecord.Started>(row(0), "the step it worked on has no end")
        assertEquals(listOf(steps[0]), first.asked)
        val next = Process()
        assertIs<Turn.AwaitingApproval>((next.store as RunLeases).withRunLease(planId) { next.enter() })
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `turn step - its scope is cancelled in a write - every entry names that write until it is reconciled`() = runBlocking<Unit> {
        val inWrite = CompletableDeferred<Unit>()
        coroutineScope {
            val first = async(Dispatchers.Default) { Process { inWrite.complete(Unit); awaitCancellation() }.enter() }
            inWrite.await()
            first.cancelAndJoin()
        }
        clock.advance(minutes = 15)

        val open = conflict(ExecutionConflictReason.StepOutcomeUnknown) { Process().enter() }
        reconcile(open.runId, assertNotNull(open.step))

        assertIs<Turn.AwaitingApproval>(Process().enter())
        assertEquals(listOf("charge:7"), system.effects)
    }

    // A request to stop.

    @Test
    fun `stop of a plan - before a link - no turn is created`() = runBlocking<Unit> {
        Process().scope { readStep<String>("plan", 1, boundTo = "the order") { "kept" } }
        openStore().stopRun(planId, by = "ops")

        val process = Process()
        conflict(ExecutionConflictReason.StopRequested) { process.enter() }

        assertEquals(emptyList(), turnRuns() + process.asked + system.effects)
    }

    @Test
    fun `stop of a plan - while a child runs - it ends at its next safe point and no step starts after it`() = runBlocking<Unit> {
        val inWrite = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val process = Process { inWrite.complete(Unit); goOn.await() }
        coroutineScope {
            val runs = async(Dispatchers.Default) { process.enter() }
            inWrite.await()
            assertEquals(false, openStore().stopRun(planId, by = "ops", reason = "wrong order").stopped)
            goOn.complete(Unit)

            val stopped = assertIs<Turn.Stopped>(runs.await())
            assertEquals(turnRun(0) to "wrong order", stopped.runId to stopped.request.reason)
        }

        val told = assertNotNull(openStore().runStop(planId))
        assertEquals(listOf(turnRun(0) to "charge"), told.completedWrites.map { it.runId to it.toolName })
        assertEquals(emptyList(), told.unknownWrites)
        assertEquals(listOf(steps[0]), process.asked, "no model call after the write")
        assertIs<StepRecord.Failed>(row(0))
        assertEquals(1, turnRuns().size)
        assertIs<Turn.Stopped>(Process().enter(), "a later entry is told the same")
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `stop of a plan - while a child waits - both are finished and the answer lists the child's writes`() = runBlocking<Unit> {
        val waiting = Process().enter()

        val stop = openStore().stopRun(planId, by = "ops")

        assertTrue(stop.stopped)
        assertEquals(listOf("charge"), stop.completedWrites.map { it.toolName })
        assertEquals(listOf(turnRun(1) to "refund"), stop.notStarted.map { it.runId to it.toolName })
        assertEquals(listOf(RunStatus.Finished, RunStatus.Finished), listOf(planId, turnRun(1)).map { run(it)!!.run.status })
        conflict(ExecutionConflictReason.RunFinished) { Process().approve(waiting) }
        assertIs<Turn.Stopped>(Process().enter())
        assertEquals(listOf("charge:7"), system.effects)
    }

    @Test
    fun `stop of a plan - resumable, then the next entry goes on`() = runBlocking<Unit> {
        val inWrite = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        coroutineScope {
            val runs = async(Dispatchers.Default) { Process { inWrite.complete(Unit); goOn.await() }.enter() }
            inWrite.await()
            openStore().stopRun(planId, by = "ops", resumable = true)
            goOn.complete(Unit)
            assertTrue(assertIs<Turn.Stopped>(runs.await()).request.resumable)
        }
        assertIs<StepRecord.Started>(row(0))
        assertEquals(RunStatus.Waiting, run(planId)!!.run.status)
        assertEquals(true, openStore().runStop(planId)?.stopped)

        val waiting = Process().enter()
        assertEquals(listOf("charge:7"), system.effects)

        openStore().stopRun(planId, by = "ops", resumable = true)
        Process().approve(waiting)
        assertNull(Process().enter())
        assertEquals(listOf("charge:7", "refund:3", "email:3"), system.effects)
    }

    // The run's record.

    @Test
    fun `record of a plan run - tells of each turn once, on the step that holds it`() = runBlocking<Unit> {
        val waiting = Process().enter()
        Process().approve(waiting)
        Process().enter()

        val linked = events("child.linked")
        val returned = events("child.returned")
        assertEquals(3 to 3, linked.size to returned.size)
        assertEquals(3, linked.map { it.getValue("op") }.toSet().size)
        assertEquals(linked.map { it.getValue("op") }, returned.map { it.getValue("op") })
        val started = events("step.started")
        assertEquals(3, started.size)
        assertTrue(started.none { turnRun(0) in it.toString() || "turn" in it.keys }, "$started")
    }

    @Test
    fun `a write of a turn that ended - is told with the outcome it has`() = runBlocking<Unit> {
        assertFailsWith<MaxStepsExceededException> { Process(maxSteps = 2).enter(listOf("Charge and write to them")) }

        assertEquals(
            system.effects.map { it.substringBefore(":") to ToolCallOutcome.Completed.name },
            events("child.write").map { it.getValue("tool").jsonPrimitive.content to it.getValue("outcome").jsonPrimitive.content },
        )
    }
}
