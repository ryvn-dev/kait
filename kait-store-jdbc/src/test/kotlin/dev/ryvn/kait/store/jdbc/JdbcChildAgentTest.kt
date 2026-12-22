@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * A parent turn that hands its step to a child agent, kept in a database: a crash after any write, a parent that lost
 * its lease and an approval decided in another process each leave the child's write run once.
 */
abstract class JdbcChildAgentTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val clock = ChildClock(Instant.parse("2026-01-05T10:00:00Z"))
    private val reserved = CopyOnWriteArrayList<String>()
    private val entered = AtomicInteger()
    private val parentRequests = AtomicInteger()
    private val childRequests = AtomicInteger()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val child = childId("r1")

    @Volatile
    private var onReserve: suspend () -> Unit = {}

    @Volatile
    private var onDelegate: suspend () -> Unit = {}

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        process().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock)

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
    private fun parent(store: RunLeases, approval: Boolean = false): Agent<String> {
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
            childAgent("stock", child, "Reserves items in stock") { _, _ ->
                onDelegate()
                ToolDecision.Allow
            }
        }
    }

    @Test
    fun `a crash after any write of a delegation never runs the child's write twice`(): Unit = runBlocking {
        val uncut = CutLeases(process())
        val answer = assertIs<Turn.Completed>(parent(uncut).start("Reserve", context = "alice", runId = "reference", owner = owner))
        val total = uncut.writes.get()

        for (cut in 1..total) {
            val runId = "r$cut"
            reserved.clear()
            entered.set(0)
            parentRequests.set(0)
            childRequests.set(0)
            val store = CutLeases(process())
            store.cutAt = cut
            val first = launch(start = CoroutineStart.LAZY) { parent(store).start("Reserve", context = "alice", runId = runId, owner = owner) }
            store.job = first
            first.start()
            first.join()

            // Another process takes over.
            val next = process()
            var ended: Turn? = null
            var stuck: ExecutionConflictException? = null
            if (next.loadRun(runId)?.run?.status != RunStatus.Finished) {
                try {
                    ended = parent(next).resume(runId, "alice", owner)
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
            assertEquals(answer.result.providerAttempts, completed.result.providerAttempts, "cut $cut")
        }
    }

    @Test
    fun `a parent whose lease ran out cannot settle its child, though the child's lease is live`(): Unit = runBlocking {
        // The root's lease runs out while the child, leased later, still holds its own.
        onDelegate = { clock.now = clock.now.plusSeconds(20) }
        onReserve = { clock.now = clock.now.plusSeconds(11) }

        val stale = assertFailsWith<ExecutionConflictException> { parent(process()).start("Reserve", context = "alice", runId = "r1", owner = owner) }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals(listOf("lamp"), reserved)
        assertNotEquals(RunStatus.Finished, process().loadRun(child)!!.run.status, "a stale parent settled its child")
        onDelegate = {}
        onReserve = {}
        clock.now = clock.now.plusSeconds(60)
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
}

@Serializable
private data class ChildReserve(val item: String)

private class ChildClock(@Volatile var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

/** The id of the child run of call 0 of step 0 of [parentId], as the runtime derives it. */
private fun childId(parentId: String): String {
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
