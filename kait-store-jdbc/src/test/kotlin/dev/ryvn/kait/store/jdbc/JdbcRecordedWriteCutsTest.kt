@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A turn's recorded write (a write tool that needs no person) cut in one process at each boundary of its call, then
 * resumed by another process over the same database: the write runs at most once.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcRecordedWriteCutsTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val handlerRuns = AtomicInteger()
    private val refund = ToolCall("c1", "refund", buildJsonObject { put("order", "order-7") })
    private val step = StepKey("tool-call:0:0", 0)

    protected val conversationTable: String get() = "${tablePrefix}conversations"

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        executions().createSchema()
        conversations().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun executions(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix)

    private fun conversations(): JdbcConversationStore = JdbcConversationStore(newDataSource(), dialect, conversationTable)

    private enum class Cut { BeforeStart, AfterStart, AfterResult, BeforeFinish }

    private class ProcessDied : RuntimeException("the process died here")

    /** The store of a process that dies at [cut]: that write and every write after it fail, as if the process had stopped. */
    private class DyingStore(private val delegate: ExecutionStore, private val cut: Cut) : ExecutionStore by delegate {
        @Volatile
        private var dead = false

        private fun alive() {
            if (dead) throw ProcessDied()
        }

        private fun die(): Nothing {
            dead = true
            throw ProcessDied()
        }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            alive()
            if (cut == Cut.BeforeFinish && status == RunStatus.Finished) die()
            return delegate.saveRun(runId, status, state, expectedVersion)
        }

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            alive()
            if (cut == Cut.BeforeStart) die()
            val version = delegate.startStep(runId, step, intent, expectedVersion)
            if (cut == Cut.AfterStart) die()
            return version
        }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            alive()
            val version = delegate.completeStep(runId, step, result, expectedVersion)
            if (cut == Cut.AfterResult) die()
            return version
        }

        override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long {
            alive()
            return delegate.failStep(runId, step, error, expectedVersion)
        }
    }

    /** Waits in [startStep] until [arrivals] processes are there, so they all start the step from the version they read. */
    private class MeetingStore(
        private val delegate: ExecutionStore,
        private val arrived: AtomicInteger,
        private val together: CompletableDeferred<Unit>,
        private val arrivals: Int,
    ) : ExecutionStore by delegate {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            if (arrived.incrementAndGet() == arrivals) together.complete(Unit)
            withTimeout(30.seconds) { together.await() }
            return delegate.startStep(runId, step, intent, expectedVersion)
        }
    }

    /** Holds the second run load of a resume, the one before the write, until [release]. */
    private class HeldStore(private val delegate: ExecutionStore, private val loaded: CompletableDeferred<Unit>, private val release: CompletableDeferred<Unit>) :
        ExecutionStore by delegate {
        private val loads = AtomicInteger()

        override suspend fun loadRun(runId: String): StoredRun? {
            if (loads.incrementAndGet() == 2) {
                loaded.complete(Unit)
                withTimeout(30.seconds) { release.await() }
            }
            return delegate.loadRun(runId)
        }
    }

    private fun agent(store: ExecutionStore, withHistory: Boolean): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(Message.Assistant("", listOf(refund)), finishReason = FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant("done"))
            }
        }
        maxRetries = 0
        executionStore = store
        if (withHistory) checkpointer = ConversationStoreCheckpointer(conversations())
        tools {
            writeTool<CutRefund>(
                "refund", "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "refund:${input.order}" },
            ) { input, _, _ ->
                handlerRuns.incrementAndGet()
                "refunded ${input.order}"
            }
        }
    }

    private suspend fun dieAt(cut: Cut, runId: String, withHistory: Boolean = true) {
        val died = runCatching {
            agent(DyingStore(executions(), cut), withHistory).start("Refund order 7", Unit, runId, conversationId = if (withHistory) "conversation-$runId" else null, owner = null)
        }.exceptionOrNull()
        assertIs<ProcessDied>(died, "the first process died at $cut")
    }

    private suspend fun record(runId: String): StepRecord? = executions().loadRun(runId)!!.stepRecord(step)

    @Test
    fun `a process that died before the write started leaves no record and the resumer runs it once`(): Unit = runBlocking {
        dieAt(Cut.BeforeStart, "cut-before-start")
        assertNull(record("cut-before-start"))
        assertEquals(0, handlerRuns.get())

        val resumed = agent(executions(), withHistory = true).resume("cut-before-start", Unit, owner = null)

        assertEquals("done", assertIs<Turn.Completed>(resumed).result.text)
        assertIs<StepRecord.Completed>(record("cut-before-start"))
        assertEquals(RunStatus.Finished, executions().loadRun("cut-before-start")!!.run.status)
        assertEquals(1, handlerRuns.get())
    }

    @Test
    fun `a process that died after the write started leaves it started and the resumer does not run it`(): Unit = runBlocking {
        dieAt(Cut.AfterStart, "cut-after-start")
        assertIs<StepRecord.Started>(record("cut-after-start"))

        val refused = assertFailsWith<ExecutionConflictException> {
            agent(executions(), withHistory = true).resume("cut-after-start", Unit, owner = null)
        }

        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertIs<StepRecord.Started>(record("cut-after-start"))
        assertEquals(RunStatus.Running, executions().loadRun("cut-after-start")!!.run.status)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a process that died after the write's result was recorded is resumed with that result`(): Unit = runBlocking {
        dieAt(Cut.AfterResult, "cut-after-result")
        assertIs<StepRecord.Completed>(record("cut-after-result"))
        assertEquals(1, handlerRuns.get())

        val resumed = assertIs<Turn.Completed>(agent(executions(), withHistory = true).resume("cut-after-result", Unit, owner = null))

        val output = resumed.result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("refunded order-7", output.text)
        assertEquals(RunStatus.Finished, executions().loadRun("cut-after-result")!!.run.status)
        assertEquals(1, handlerRuns.get())
    }

    @Test
    fun `a process that died after saving history but before finishing is finished by a resume without another save`(): Unit = runBlocking {
        dieAt(Cut.BeforeFinish, "cut-saved")
        val saved = conversations().load("conversation-cut-saved")
        assertTrue(saved.messages.isNotEmpty())

        val resumed = agent(executions(), withHistory = true).resume("cut-saved", Unit, owner = null)

        assertEquals("done", assertIs<Turn.Completed>(resumed).result.text)
        assertEquals(saved, conversations().load("conversation-cut-saved"))
        assertEquals(RunStatus.Finished, executions().loadRun("cut-saved")!!.run.status)
        assertEquals(1, handlerRuns.get())
    }

    @Test
    fun `a process that died after saving history is refused on a stale resume with KAIT-E124 once another turn was saved`(): Unit = runBlocking {
        dieAt(Cut.BeforeFinish, "cut-before-finish")
        assertIs<StepRecord.Completed>(record("cut-before-finish"))
        val saved = conversations().load("conversation-cut-before-finish")
        assertTrue(saved.messages.isNotEmpty())
        conversations().save("conversation-cut-before-finish", saved.messages + Message.User("Another turn"), saved.version)

        val moved = assertFailsWith<ConversationVersionConflictException> {
            agent(executions(), withHistory = true).resume("cut-before-finish", Unit, owner = null)
        }

        assertEquals("KAIT-E124", moved.code)
        assertEquals(RunStatus.Running, executions().loadRun("cut-before-finish")!!.run.status)
        assertEquals(1, handlerRuns.get())
    }

    @Test
    fun `two resumers that start the write from the same version run it once and the loser gets KAIT-E126`(): Unit = runBlocking {
        dieAt(Cut.BeforeStart, "race-start", withHistory = false)
        val arrived = AtomicInteger()
        val together = CompletableDeferred<Unit>()

        val outcomes = withContext(Dispatchers.Default) {
            List(2) {
                async {
                    runCatching {
                        agent(MeetingStore(executions(), arrived, together, arrivals = 2), withHistory = false)
                            .resume("race-start", Unit, owner = null)
                    }
                }
            }.map { it.await() }
        }

        assertEquals(1, handlerRuns.get())
        assertEquals(1, outcomes.count { it.getOrNull() is Turn.Completed })
        val loser = assertIs<ExecutionConflictException>(outcomes.mapNotNull { it.exceptionOrNull() }.single())
        assertTrue(loser.reason in setOf(ExecutionConflictReason.StaleVersion, ExecutionConflictReason.RunFinished), "${loser.reason}")
        assertEquals("KAIT-E126", loser.code)
        assertEquals(RunStatus.Finished, executions().loadRun("race-start")!!.run.status)
    }

    @Test
    fun `a resumer that read the run before another finished it replays the write and its stale finish gets KAIT-E126`(): Unit = runBlocking {
        dieAt(Cut.BeforeStart, "race-finish", withHistory = false)
        val loaded = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        val stale = withContext(Dispatchers.Default) {
            val held = async {
                runCatching { agent(HeldStore(executions(), loaded, release), withHistory = false).resume("race-finish", Unit, owner = null) }
            }
            withTimeout(30.seconds) { loaded.await() }
            assertIs<Turn.Completed>(agent(executions(), withHistory = false).resume("race-finish", Unit, owner = null))
            release.complete(Unit)
            held.await()
        }

        val conflict = assertIs<ExecutionConflictException>(stale.exceptionOrNull())
        assertEquals(ExecutionConflictReason.RunFinished, conflict.reason)
        assertEquals("KAIT-E126", conflict.code)
        val finished = executions().loadRun("race-finish")!!.run
        assertEquals(RunStatus.Finished, finished.status)
        assertTrue(conflict.expectedVersion!! < finished.version, "${conflict.expectedVersion} < ${finished.version}")
        assertEquals(1, handlerRuns.get())
    }
}

@Serializable
private data class CutRefund(val order: String)
