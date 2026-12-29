@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A parent turn that hands its step to a child agent, kept in a database: a crash after any write, a parent that lost
 * its lease and an approval decided in another process each leave the child's write run once.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcChildAgentTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val reserved = CopyOnWriteArrayList<String>()
    private val entered = AtomicInteger()
    private val parentRequests = AtomicInteger()
    private val childRequests = AtomicInteger()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val child = childId("r1")

    @Volatile
    private var onReserve: suspend () -> Unit = {}

    @Volatile
    private var onChildModel: suspend () -> Unit = {}

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        process().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)

    private fun parentModel(): ChatModel = FakeModel { request ->
        parentRequests.incrementAndGet()
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("p1", "stock", buildJsonObject { put("message", "reserve the lamp") }))),
                Usage(10, 1), FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("parent got: ${output.text}"), Usage(10, 1))
        }
    }

    private fun childModel(): ChatModel = FakeModel { request ->
        childRequests.incrementAndGet()
        onChildModel()
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("c1", "reserve", buildJsonObject { put("item", "lamp") }))),
                Usage(5, 2), FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("reserved ${output.text}"), Usage(5, 2))
        }
    }

    /** The parent and its child agent over one [store], as one process builds them. */
    private fun parent(
        store: RunLeases,
        approval: Boolean = false,
        history: ConversationStore? = null,
        allow: ToolDecision = ToolDecision.Allow,
        configure: AgentBuilder<String>.() -> Unit = {},
    ): Agent<String> {
        val child = createAgent<String> {
            model = childModel()
            executionStore = store
            maxRetries = 0
            tools {
                val reserve: suspend (ChildReserve, String, String) -> String = { request, _, _ ->
                    entered.incrementAndGet()
                    onReserve()
                    reserved += request.item
                    "the ${request.item}"
                }
                if (approval) {
                    writeTool<ChildReserve>(
                        "reserve", "Reserve an item",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { request, principal -> "reserve:$principal:${request.item}" },
                        approval = requireApproval(
                            principal = { _, principal -> principal },
                            tenant = { _, _ -> "acme" },
                            domainVersion = { _, _ -> "stock@1" },
                            approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                            expiresIn = 30.minutes,
                        ),
                        handler = reserve,
                    )
                } else {
                    writeTool<ChildReserve>(
                        "reserve", "Reserve an item",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { request, principal -> "reserve:$principal:${request.item}" },
                        handler = reserve,
                    )
                }
            }
        }
        return createAgent<String> {
            model = parentModel()
            executionStore = store
            maxRetries = 0
            if (history != null) checkpointer = ConversationStoreCheckpointer(history)
            configure()
            childAgent("stock", child, "Reserves items in stock") { _, _ -> allow }
        }
    }

    @Test
    fun `a crash after any write of a delegation never runs the child's write twice`(): Unit = runBlocking {
        val uncut = CutLeases(process())
        val answer = assertIs<Turn.Completed>(parent(uncut).start("Reserve", context = "alice", runId = "reference", owner = owner))
        val total = uncut.writes.get()

        for (cut in 1..total) {
            val runId = "r$cut"
            val guest = "guest-$cut"
            reserved.clear()
            entered.set(0)
            parentRequests.set(0)
            childRequests.set(0)
            val store = CutLeases(process())
            store.cutAt = cut
            val first = launch(start = CoroutineStart.LAZY) { parent(store).start("Reserve", context = guest, runId = runId, owner = owner) }
            store.job = first
            first.start()
            first.join()

            // Another process takes over.
            val next = process()
            var ended: Turn? = null
            var stuck: ExecutionConflictException? = null
            if (next.loadRun(runId)?.run?.status != RunStatus.Finished) {
                try {
                    ended = parent(next).resume(runId, guest, owner)
                } catch (e: ExecutionConflictException) {
                    stuck = e
                }
            }

            assertTrue(entered.get() <= 1, "cut $cut entered the reservation ${entered.get()} times")
            if (stuck != null) {
                assertTrue(
                    stuck.reason == ExecutionConflictReason.StepRunning || stuck.reason == ExecutionConflictReason.StepOutcomeUnknown,
                    "cut $cut: ${stuck.reason}",
                )
                assertEquals(emptyList(), reserved, "cut $cut")
                continue
            }
            assertEquals(listOf("lamp"), reserved, "cut $cut")
            assertEquals(RunStatus.Finished, next.loadRun(runId)!!.run.status, "cut $cut")
            assertEquals(RunStatus.Finished, next.loadRun(childId(runId))!!.run.status, "cut $cut")
            assertEquals(2, parentRequests.get(), "cut $cut asked the parent's model again")
            assertEquals(2, childRequests.get(), "cut $cut asked the child's model again")
            val completed = ended as? Turn.Completed ?: continue
            assertEquals(answer.result.text, completed.result.text, "cut $cut")
            assertEquals(answer.result.usage.inputTokens, completed.result.usage.inputTokens, "cut $cut charged the child again")
            // An attempt is counted before it is sent, so a cut between the two counts one that was never sent.
            val attempts = answer.result.providerAttempts
            assertTrue(completed.result.providerAttempts in attempts..attempts + 1, "cut $cut: ${completed.result.providerAttempts} attempts")
        }
    }

    @Test
    fun `a parent whose lease ran out cannot settle its child, though the child's lease is live`(): Unit = runBlocking {
        // The root's lease runs out by the database's time while the child still holds its own.
        onReserve = {
            newDataSource().connection.use { connection ->
                connection.createStatement().use { it.executeUpdate("UPDATE ${tablePrefix}run_leases SET until_ms = 0 WHERE run_id = 'r1'") }
            }
        }

        val stale = assertFailsWith<ExecutionConflictException> { parent(process()).start("Reserve", context = "alice", runId = "r1", owner = owner) }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals(listOf("lamp"), reserved)
        assertNotEquals(RunStatus.Finished, process().loadRun(child)!!.run.status, "a stale parent settled its child")
        onReserve = {}
        val turn = assertIs<Turn.Completed>(parent(process()).resume("r1", "alice", owner))
        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), reserved)
    }

    @Test
    fun `a child's approval is decided through the root in another process, and its write runs once`(): Unit = runBlocking {
        val paused = assertIs<Turn.AwaitingApproval>(parent(process(), approval = true).start("Reserve", context = "alice", runId = "r1", owner = owner))
        val alias = paused.approvals.single().approvalId
        assertEquals(listOf(alias), parent(process(), approval = true).pendingApprovals("r1", owner).map { it.approvalId })
        val stranger = assertFailsWith<ExecutionConflictException> {
            parent(process(), approval = true).resume("r1", "mallory", TurnOwner("mallory", "acme"), ApprovalDecision.approve(alias, by = "manager-bob"))
        }
        assertEquals(ExecutionConflictReason.RunNotFound, stranger.reason)

        val turn = assertIs<Turn.Completed>(
            parent(process(), approval = true).resume("r1", "alice", owner, ApprovalDecision.approve(alias, by = "manager-bob")),
        )
        val contrary = assertFailsWith<ExecutionConflictException> {
            parent(process(), approval = true).resume("r1", "alice", owner, ApprovalDecision.reject(alias, by = "manager-bob", message = "No."))
        }

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(listOf("lamp"), reserved)
        assertEquals(ExecutionConflictReason.RunFinished, contrary.reason)
    }

    @Test
    fun `a child whose credentials were refused after its write goes on in another process and writes once`(): Unit = runBlocking {
        for (status in listOf(401, 403)) {
            val runId = "refused-$status"
            reserved.clear()
            childRequests.set(0)
            onChildModel = { if (reserved.isNotEmpty()) throw ProviderException(status, "credentials refused") }
            val refused = assertFailsWith<ProviderException> { parent(process()).start("Reserve", context = "alice", runId = runId, owner = owner) }
            assertEquals(status, refused.statusCode)
            assertEquals(2, childRequests.get(), "a refused request was sent again without new credentials")

            onChildModel = {}
            val turn = assertIs<Turn.Completed>(parent(process()).resume(runId, "alice", owner))

            assertEquals("parent got: reserved the lamp", turn.result.text)
            assertEquals(listOf("lamp"), reserved)
            assertEquals(5, turn.result.providerAttempts, "the refused attempt stays counted")
        }
    }

    @Test
    fun `a delegation cancelled at the child's model or in its write is taken over by another process without a second write`(): Unit =
        runBlocking {
            for (where in listOf("model", "write")) {
                val runId = "cancelled-$where"
                reserved.clear()
                entered.set(0)
                val reached = CompletableDeferred<Unit>()
                val stop: suspend () -> Unit = {
                    reached.complete(Unit)
                    awaitCancellation()
                }
                if (where == "model") onChildModel = stop else onReserve = stop
                val running = launch { parent(process()).start("Reserve", context = "alice", runId = runId, owner = owner) }
                reached.await()
                running.cancelAndJoin()
                onChildModel = {}
                onReserve = {}

                if (where == "model") {
                    assertIs<Turn.Completed>(parent(process()).resume(runId, "alice", owner))
                    assertEquals(listOf("lamp"), reserved)
                } else {
                    repeat(2) { assertFailsWith<ExecutionConflictException> { parent(process()).resume(runId, "alice", owner) } }
                    assertEquals(emptyList(), reserved)
                    assertEquals(RunStatus.Running, process().loadRun(runId)!!.run.status)
                }
                assertEquals(1, entered.get(), where)
            }
        }

    @Test
    fun `the root's record names its child's unknown write until it is reconciled and the root resumed`(): Unit = runBlocking {
        onReserve = { throw java.io.IOException("connection reset") }
        // An hour ago by its clock, so the write's own lease has ended by the database's time.
        val earlier = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, Clock.offset(Clock.systemUTC(), java.time.Duration.ofHours(-1)))
        assertFailsWith<ExecutionConflictException> { parent(earlier).start("Reserve", context = "alice", runId = "r1", owner = owner) }
        suspend fun summary() = process().runRecord("r1")["summary"]!!.jsonObject

        val open = summary()
        val named = open["childWrites"]!!.jsonArray.single().jsonObject
        assertEquals("reconcile", open["next"]!!.jsonPrimitive.content)
        assertEquals(listOf(child, "reserve", "tool-call:0:0"), listOf("runId", "tool", "step").map { named[it]!!.jsonPrimitive.content })

        val store = process()
        store.withRunLease(child) { store.reconcileCompleted(child, StepKey("tool-call:0:0", 0), "the lamp") }
        val turn = assertIs<Turn.Completed>(parent(process()).resume("r1", "alice", owner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals("done", summary()["next"]!!.jsonPrimitive.content)
        assertEquals(null, summary()["childWrites"])
    }

    @Test
    fun `a child that failed after its write tells the parent of it from its stored receipt`(): Unit = runBlocking {
        onChildModel = { if (reserved.isNotEmpty()) throw ProviderException(400, "bad request") }

        val turn = assertIs<Turn.Completed>(parent(process()).start("Reserve", context = "alice", runId = "r1", owner = owner))

        assertTrue("took effect: 'reserve'" in turn.result.text, turn.result.text)
        assertEquals("done", process().runRecord("r1")["summary"]!!.jsonObject["next"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a refusal recorded by a process that could not finish the turn is what the next process answers with`(): Unit = runBlocking {
        assertIs<Turn.AwaitingApproval>(parent(process(), approval = true).start("Reserve", context = "alice", runId = "r1", owner = owner))
        val store = process()
        val dying = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
                if (runId == "r1" && status == RunStatus.Finished) throw java.io.IOException("died")
                return store.saveRun(runId, status, state, expectedVersion)
            }
        }
        val refusing = parent(dying, approval = true) { middleware { wrapToolCall { _, _ -> throw ToolDeniedException("stock", "closed") } } }
        assertFailsWith<ToolDeniedException> { refusing.resume("r1", "alice", owner) }

        val turn = assertIs<Turn.Completed>(parent(process(), approval = true).resume("r1", "alice", owner))

        assertTrue("tool call denied" in turn.result.text, turn.result.text)
        val ends = process().runRecord("r1")["events"]!!.jsonArray.map { it.jsonObject }.filter { it["from"]?.jsonPrimitive?.content == "Executing" }
        assertEquals(listOf("Rejected"), ends.map { it["outcome"]!!.jsonPrimitive.content })
        assertEquals(emptyList(), reserved)
        assertEquals(listOf(RunStatus.Finished, RunStatus.Finished), listOf("r1", child).map { process().loadRun(it)!!.run.status })
    }

    /** Starts [runId], which pauses for its child's reservation, and returns the decision that approves it. */
    private suspend fun approvalOf(runId: String): ApprovalDecision {
        reserved.clear()
        entered.set(0)
        val paused = parent(process(), approval = true).start("Reserve", context = "alice", runId = runId, owner = owner)
        return ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(paused).approvals.single().approvalId, by = "manager-bob")
    }

    private suspend fun assertFinished(runId: String, decision: ApprovalDecision) {
        assertEquals(RunStatus.Finished, process().loadRun(runId)!!.run.status, runId)
        for (decisions in listOf(arrayOf(decision), emptyArray())) {
            val finished = assertFailsWith<ExecutionConflictException>(runId) {
                parent(process(), approval = true).resume(runId, "alice", owner, *decisions)
            }
            assertEquals(ExecutionConflictReason.RunFinished to runId, finished.reason to finished.runId)
        }
    }

    @Test
    fun `a decision for a child whose end was lost before or after the commit is answered from the parent's state`(): Unit = runBlocking {
        for ((stored, decided) in listOf(false to false, false to true, true to false, true to true)) {
            val runId = "ended-$stored-$decided"
            val approve = approvalOf(runId)
            val refusing = parent(
                EndLost(process(), childId(runId), stored), approval = true, allow = ToolDecision.Deny("no more delegation"),
            ) { throwOnToolError = true }
            assertFailsWith<IOException>(runId) { refusing.resume(runId, "alice", owner, *if (decided) arrayOf(approve) else emptyArray()) }
            assertEquals(
                listOf(RunStatus.Waiting, if (stored) RunStatus.Finished else RunStatus.Waiting),
                listOf(runId, childId(runId)).map { process().loadRun(it)!!.run.status }, runId,
            )

            if (stored && !decided) {
                val refused = assertFailsWith<KaitConfigurationException> {
                    parent(process(), approval = true).resume(runId, "alice", owner, approve)
                }
                assertEquals("KAIT-E139", refused.code)
                assertTrue("Run '$runId' no longer waits for approval '${approve.approvalId}'" in refused.message!!, refused.message)
                assertTrue("its status is Waiting: resume it without this decision" in refused.message!!, refused.message)
                assertTrue("kait:child:" !in refused.message!!, refused.message)
                assertEquals(RunStatus.Waiting, process().loadRun(runId)!!.run.status)
                assertIs<Turn.Completed>(parent(process(), approval = true).resume(runId, "alice", owner))
            } else {
                assertIs<Turn.Completed>(parent(process(), approval = true).resume(runId, "alice", owner, approve), runId)
            }

            assertFinished(runId, approve)
            assertEquals(if (stored) emptyList() else listOf("lamp"), reserved, runId)
            assertEquals(if (stored) 0 else 1, entered.get(), runId)
        }
    }

    @Test
    fun `the same decision passed again after the child used it or the parent finished runs no write twice`(): Unit = runBlocking {
        for (finished in listOf(false, true)) {
            val runId = "again-$finished"
            val approve = approvalOf(runId)
            if (finished) {
                val losing = EndLost(process(), runId, stored = true)
                assertFailsWith<IOException> { parent(losing, approval = true).resume(runId, "alice", owner, approve) }
            } else {
                val failing = RootSavesFail(process(), runId)
                onChildModel = { if (reserved.isNotEmpty()) failing.down = true }
                assertFailsWith<IllegalStateException> { parent(failing, approval = true).resume(runId, "alice", owner, approve) }
                onChildModel = {}
                assertEquals(
                    listOf(RunStatus.Running, RunStatus.Finished), listOf(runId, childId(runId)).map { process().loadRun(it)!!.run.status },
                )
                val turn = assertIs<Turn.Completed>(parent(process(), approval = true).resume(runId, "alice", owner, approve))
                assertEquals("parent got: reserved the lamp", turn.result.text)
            }

            assertFinished(runId, approve)
            assertEquals(1, entered.get(), runId)
            assertEquals(listOf("lamp"), reserved, runId)
        }
    }

    @Test
    fun `a child's receipt read by two processes is charged once and gives no attempt back`(): Unit = runBlocking {
        val failing = RootSavesFail(process(), "r1")
        // The root's saves fail from the child's last answer on: its receipt is written and the root never settles.
        onChildModel = { if (reserved.isNotEmpty()) failing.down = true }
        assertFailsWith<IllegalStateException> { parent(failing).start("Reserve", context = "alice", runId = "r1", owner = owner) }
        assertEquals(RunStatus.Finished, process().loadRun(child)!!.run.status)
        assertFailsWith<IllegalStateException> { parent(RootSavesFail(process(), "r1").also { it.down = true }).resume("r1", "alice", owner) }

        val turn = assertIs<Turn.Completed>(parent(process()).resume("r1", "alice", owner))

        assertEquals("parent got: reserved the lamp", turn.result.text)
        assertEquals(30, turn.result.usage.inputTokens)
        assertEquals(6, turn.result.usage.outputTokens)
        assertEquals(4, turn.result.providerAttempts)
        assertEquals(2, childRequests.get())
        assertEquals(listOf("lamp"), reserved)
    }

    @Test
    fun `a finished child's run is deleted only once the run above it finished`(): Unit = runBlocking {
        val failing = RootSavesFail(process(), "r1")
        onChildModel = { if (reserved.isNotEmpty()) failing.down = true }
        assertFailsWith<IllegalStateException> {
            parent(failing).start("Reserve", context = "alice", runId = "r1", owner = owner)
        }
        assertEquals(RunStatus.Finished, process().loadRun(child)!!.run.status)
        val later = Instant.now().plusSeconds(3_600)

        assertEquals(0, process().deleteFinishedRuns(later, 10))

        assertIs<Turn.Completed>(parent(process()).resume("r1", "alice", owner))
        assertEquals(listOf("lamp"), reserved)
        assertEquals(2, process().deleteFinishedRuns(later, 10))
        assertNull(process().loadRun(child))
        assertNull(process().loadRun("r1"))
    }

    @Test
    fun `a turn stopped around its history save adds one answer to the conversation or reports the conflict`(): Unit = runBlocking {
        for ((landed, moved) in listOf(false to false, true to false, true to true)) {
            val runId = "history-$landed-$moved"
            val conversation = "thread-$landed-$moved"
            reserved.clear()
            parentRequests.set(0)
            val history = JdbcConversationStore(newDataSource(), dialect, "${tablePrefix}conversations").also { it.createSchema() }
            val cut = CutConversations(history, landed)
            val first = launch(start = CoroutineStart.LAZY) {
                parent(process(), history = cut).start("Reserve", context = "alice", runId = runId, conversationId = conversation, owner = owner)
            }
            cut.job = first
            first.start()
            first.join()
            assertTrue(first.isCancelled, "the turn ran to its end")

            if (moved) {
                val open = history.load(conversation)
                history.save(conversation, open.messages + Message.User("Another turn"), open.version)
                val conflict = assertFailsWith<ConversationVersionConflictException> { parent(process(), history = history).resume(runId, "alice", owner) }
                assertEquals("KAIT-E124", conflict.code)
            } else {
                assertIs<Turn.Completed>(parent(process(), history = history).resume(runId, "alice", owner))
            }

            val saved = history.load(conversation)
            assertEquals(if (moved) 2L else 1L, saved.version)
            assertEquals(1, saved.messages.count { it is Message.Assistant && it.text == "parent got: reserved the lamp" })
            assertEquals(2, parentRequests.get(), "the parent's model was asked again")
            assertEquals(listOf("lamp"), reserved)
        }
    }
}

@Serializable
internal data class ChildReserve(val item: String)

/** The id of the child run of call 0 of step 0 of [parentId], as the runtime derives it. */
internal fun childId(parentId: String): String {
    val bytes = ByteArrayOutputStream()
    for (part in listOf(parentId, "0", "0")) {
        val utf8 = part.toByteArray(Charsets.UTF_8)
        bytes.write(utf8.size ushr 24)
        bytes.write(utf8.size ushr 16)
        bytes.write(utf8.size ushr 8)
        bytes.write(utf8.size)
        bytes.write(utf8)
    }
    return "kait:child:v1:" + MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** [store] whose saves of run [runId] fail while [down], as for a process that lost its database. */
private class RootSavesFail(private val store: JdbcExecutionStore, private val runId: String) : RunLeases by store {
    @Volatile
    var down: Boolean = false

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        if (down && runId == this.runId) throw IllegalStateException("store down")
        return store.saveRun(runId, status, state, expectedVersion)
    }
}

/** The recording [store] as a process sees it whose save that finishes run [runId] gets no answer, though [stored] or not. */
private class EndLost(private val store: JdbcExecutionStore, private val runId: String, private val stored: Boolean) :
    RunRecords by store, RunLeases {
    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
        val lost = runId == this.runId && status == RunStatus.Finished
        if (lost && !stored) throw IOException("connection reset")
        return store.saveRun(runId, status, state, expectedVersion).also { if (lost) throw IOException("connection reset") }
    }
}

/** [history] whose first save cancels [job], after the save landed when [landed] and before it otherwise. */
private class CutConversations(private val history: JdbcConversationStore, private val landed: Boolean) : ConversationStore {
    @Volatile
    var job: Job? = null

    override suspend fun load(conversationId: String): VersionedConversation = history.load(conversationId)

    override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        if (landed) history.save(conversationId, messages, expectedVersion)
        job?.cancel()
        currentCoroutineContext().ensureActive()
        error("not reached")
    }
}

/** [store] with a cut: once its [cutAt]th write committed, [job] is cancelled there, as a process that stops. */
private class CutLeases(private val store: JdbcExecutionStore) : RunLeases by store {
    val writes = AtomicInteger()

    @Volatile
    var cutAt: Int = 0

    @Volatile
    var job: Job? = null

    private suspend fun <T> write(block: suspend () -> T): T {
        val result = block()
        if (writes.incrementAndGet() == cutAt) {
            job?.cancel()
            currentCoroutineContext().ensureActive()
        }
        return result
    }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        write { store.saveRun(runId, status, state, expectedVersion) }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        write { store.startStep(runId, step, intent, expectedVersion) }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        write { store.completeStep(runId, step, result, expectedVersion) }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        write { store.failStep(runId, step, error, expectedVersion) }
}
