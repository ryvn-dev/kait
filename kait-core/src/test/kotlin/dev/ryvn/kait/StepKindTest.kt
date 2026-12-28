@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class RoomKind(val room: String)

/** One step id and version read as another kind of step than the one that wrote its record: refused by every reader. */
class StepKindTest {
    private val store = InMemoryExecutionStore()
    private val step = StepKey("shared", 1)
    private val room = buildJsonObject { put("room", "12") }
    private var ran = 0

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        executionStore = store
        maxRetries = 0
        tools {
            writeTool<RoomKind>(
                "book_room", "Books a room.", allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "book:${input.room}" },
                approval = requireApproval(
                    principal = { _, _ -> "sam" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 10.minutes,
                ),
            ) { _, _, _ -> ran++; "booked" }
        }
    }

    private suspend fun read(runId: String, block: suspend () -> String = { "read" }): String =
        agent.runScope(store, runId) { readStep<String>("shared", 1, boundTo = room) { ran++; block() } }

    private suspend fun durable(runId: String, block: suspend () -> String = { "done" }): String =
        agent.runScope(store, runId) { durableStep<String>("shared", 1, boundTo = room) { ran++; block() } }

    private suspend fun approved(runId: String): ApprovalCall = agent.runScope(store, runId) {
        callAfterApproval("shared", 1, "book_room", room, "sam", "acme", "1", Instant.now().plusSeconds(600))
    }

    private suspend fun approve(runId: String) {
        val waiting = assertIs<ApprovalCall.Waiting>(approved(runId))
        store.decideApproval(runId, waiting.approval.approvalId, true, "manager-ann")
    }

    /** [call] throws KAIT-E133 naming [recorded] as the kind on record, runs nothing and leaves the record as it is. */
    private suspend fun refused(runId: String, recorded: String, key: StepKey = step, call: suspend () -> Any?) {
        val before = store.loadRun(runId)!!
        ran = 0
        val refusal = assertFailsWith<KaitConfigurationException>("$runId read as another kind") { call() }
        assertEquals("KAIT-E133", refusal.code, refusal.message)
        assertTrue("is recorded as $recorded" in refusal.message!!, refusal.message)
        assertEquals(before.stepRecord(key) is StepRecord.Started, "reconcileCompleted" in refusal.message!!, refusal.message)
        assertEquals(0, ran)
        val after = store.loadRun(runId)!!
        assertEquals(before.steps, after.steps)
        assertEquals(before.approvals, after.approvals)
    }

    @Test
    fun `a read step's record is refused by a durable step, a call after approval and a reconciler`() = runBlocking<Unit> {
        read("completed")
        assertFailsWith<ToolException> { read("failed") { throw ToolException("read", "gone") } }

        for (runId in listOf("completed", "failed")) {
            refused(runId, "a read step") { durable(runId) }
            refused(runId, "a read step") { approved(runId) }
            refused(runId, "a read step") { store.reconcileCompleted(runId, step, "done") }
            refused(runId, "a read step") { store.reconcileFailed(runId, step, "not done") }
        }
        assertEquals("read", read("completed") { error("must not run") })
    }

    @Test
    fun `a durable step's record is refused by a read step and by a call after approval`() = runBlocking<Unit> {
        durable("completed")
        assertFailsWith<ToolException> { durable("failed") { throw ToolException("work", "not done") } }
        assertFailsWith<UnknownToolOutcomeException> { durable("started") { throw IOException("reset") } }

        for (runId in listOf("completed", "failed", "started")) {
            refused(runId, "a durable step") { read(runId) }
            refused(runId, "a durable step") { approved(runId) }
        }
        store.reconcileCompleted("started", step, "done")
        refused("started", "a durable step") { read("started") }
    }

    @Test
    fun `a tool call's record is refused by a read step and by a durable step`() = runBlocking<Unit> {
        approve("completed")
        assertIs<ApprovalCall.Done>(approved("completed"))
        store.decideApproval("refused", assertIs<ApprovalCall.Waiting>(approved("refused")).approval.approvalId, false, "manager-ann")
        assertEquals(ToolCallOutcome.Rejected, assertIs<ApprovalCall.Done>(approved("refused")).result.outcome)
        assertEquals(null, store.loadRun("refused")!!.stepRecord(step)!!.intent)

        for (runId in listOf("completed", "refused")) {
            refused(runId, "a tool call") { read(runId) }
            refused(runId, "a tool call") { durable(runId) }
        }
    }

    @Test
    fun `a record the application wrote in its own form is no read step`() = runBlocking<Unit> {
        val created = store.saveRun("own", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        store.completeStep("own", step, buildJsonObject { put("answer", 42) }, created)

        refused("own", "a step in another form") { read("own") }
    }

    @Test
    fun `another version of the id is another step, of any kind`() = runBlocking<Unit> {
        read("r1")

        val second = agent.runScope(store, "r1") { durableStep<String>("shared", 2, boundTo = room) { "done" } }

        assertEquals("done", second)
        assertEquals("read", read("r1") { error("must not run") })
    }

    @Test
    fun `a turn refuses a read step's record of its own write, waiting for a person or not`() = runBlocking<Unit> {
        val alice = Customer("alice")
        val desk = TurnDesk()
        val written = StepKey("tool-call:0:0", 0)
        suspend fun readAsWrite(runId: String) = store.withRunLease(runId) {
            desk.agent(FakeModel.scripted("unused"), store).runScope(store, runId, alice) {
                readStep<String>(written.id, written.version, boundTo = "x") { "read" }
            }
        }

        val plain = TurnScript(calls(book("c1")))
        fun plainAgent(on: ExecutionStore) = desk.agent(plain.model(), on, booking = BookingTool.Plain)
        val stops = FaultyStore(store).apply { stopAt(StorePoint.StepStart) }
        assertFailsWith<ProcessStopped> { plainAgent(stops).start("Book it", alice, "plain", owner = aliceOwner) }
        readAsWrite("plain")
        refused("plain", "a read step", written) { plainAgent(store).resume("plain", alice, aliceOwner) }

        val script = TurnScript(calls(book("c1")))
        val agent = desk.agent(script.model(), store)
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book it", alice, "waits", owner = aliceOwner))
        val approval = paused.approvals.single().approvalId
        readAsWrite("waits")
        refused("waits", "a read step", written) { agent.resume("waits", alice, aliceOwner) }
        assertFailsWith<KaitConfigurationException> {
            agent.resume("waits", alice, aliceOwner, ApprovalDecision.reject(approval, by = "manager-bob", message = "No"))
        }.also { assertEquals("KAIT-E133", it.code) }
        assertFailsWith<KaitConfigurationException> { agent.resume("waits", alice, aliceOwner) }.also { assertEquals("KAIT-E133", it.code) }
        assertEquals(emptyList(), desk.ops)
        assertEquals(1, script.requests.size)
    }

    @Test
    fun `a delegating turn refuses a read step's record of its child's write`() = runBlocking<Unit> {
        val alice = Customer("alice")
        val shop = Shop()
        val parent = shop.parent(store, shop.child(store, approval = true))
        val paused = assertIs<Turn.AwaitingApproval>(parent.start("Reserve", alice, "r1", owner = aliceOwner))
        val binding = store.listApprovals(limit = 10).single().binding
        store.withRunLease(binding.runId) {
            shop.child(store, approval = true).runScope(store, binding.runId, alice) {
                readStep<String>(binding.step.id, binding.step.version, boundTo = "x") { "read" }
            }
        }

        val refusal = assertFailsWith<KaitConfigurationException> {
            parent.resume("r1", alice, aliceOwner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob"))
        }
        assertEquals("KAIT-E133", refusal.code, refusal.message)
        assertEquals(emptyList(), shop.reserved)
    }

    @Test
    fun `records that 0_2_0-alpha_2 wrote are read as the kinds they are`() = runBlocking<Unit> {
        // Printed from the store of that release after the same calls; only the approval id is this run's.
        val durableIntent = """{"step":"shared","version":1,"boundTo":"sha256:cbb469a3830443ff39fda7094e140f43cda0a5a91232b67460b0b62aacbdd4b6"}"""
        record("durable-completed", durableIntent, completed = """{"v":1,"result":"done"}""")
        record("durable-failed", durableIntent, failed = """{"v":1,"type":"dev.ryvn.kait.ToolException","code":"KAIT-E104","message":"KAIT-E104: not done"}""")
        record("durable-started", durableIntent)
        for (runId in listOf("durable-completed", "durable-failed", "durable-started")) refused(runId, "a durable step") { read(runId) }
        assertEquals("done", durable("durable-completed") { error("must not run") })
        assertTrue("not done" in assertFailsWith<DurableStepFailedException> { durable("durable-failed") }.message!!)
        store.reconcileCompleted("durable-started", step, "done")
        assertEquals("done", durable("durable-started") { error("must not run") })

        approve("tool-completed")
        val approval = store.loadRun("tool-completed")!!.approvals.single().approvalId
        val toolIntent = """{"v":1,"tool":"book_room","argumentsHash":"sha256:1a078b6bb52b003f6de7234de3bc8f7cbfb801ba4ef5f87b05559917c66ab2a0",""" +
            """"approvalId":"$approval","idempotencyKey":"book:12","owner":"8c5ad726-e678-4567-94fa-9b8e0aede95c","leaseUntil":"2026-12-23T18:06:06.931557Z"}"""
        record("tool-completed", toolIntent, completed = """{"v":1,"outcome":"completed","text":"booked"}""")
        record("tool-refused", null, failed = """{"v":1,"outcome":"rejected","text":"Error: tool call denied: approval 'a1' was denied"}""")
        for (runId in listOf("tool-completed", "tool-refused")) {
            refused(runId, "a tool call") { read(runId) }
            refused(runId, "a tool call") { durable(runId) }
        }
        assertEquals("booked", assertIs<ApprovalCall.Done>(approved("tool-completed")).result.text)
        assertEquals(0, ran)
    }

    private suspend fun record(runId: String, intent: String?, completed: String? = null, failed: String? = null) {
        var version = store.loadRun(runId)?.run?.version ?: store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        if (intent != null) version = store.startStep(runId, step, Json.parseToJsonElement(intent), version)
        completed?.let { store.completeStep(runId, step, Json.parseToJsonElement(it), version) }
        failed?.let { store.failStep(runId, step, Json.parseToJsonElement(it), version) }
    }

    @Test
    fun `the runtime reads a step's record only by its kind`() {
        val sources = File("src/main/kotlin").walkTopDown().filter { it.extension == "kt" }
        val readers = sources.filter { file -> Regex("""\bstepRecord\(""").containsMatchIn(file.readText()) }
        assertEquals(listOf("StepKinds.kt"), readers.map { it.name }.toList())
    }
}
