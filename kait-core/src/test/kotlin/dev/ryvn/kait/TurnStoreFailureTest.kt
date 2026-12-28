@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** One store call of a turn fails with the store's own exception and every later one works: the turn keeps its state. */
class TurnStoreFailureTest {
    @Serializable
    private data class Payment(val order: String)

    /** What a store of the application throws: no type the runtime knows. */
    private class DriverFailure(message: String) : RuntimeException(message)

    private enum class Fault { ModelSave, StepSave, StepStart, StepEnd, StoreTime, StepRead, EventWrite, FinalSave }

    private class MovableClock : Clock() {
        var ahead: Duration = Duration.ZERO
        override fun instant(): Instant = Instant.now().plus(ahead)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
    }

    /** [kept] whose first call at [fault] throws; with [fault] null it never fails. */
    private open class FailingStore(protected val kept: ExecutionStore, private val fault: Fault?) : ExecutionStore by kept {
        var failed = false

        protected fun failAt(point: Fault) {
            if (point != fault || failed) return
            failed = true
            throw DriverFailure("the database was restarted")
        }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            when ((state as? JsonObject)?.get("phase")?.jsonPrimitive?.content) {
                "model" -> failAt(Fault.ModelSave)
                "tools" -> failAt(Fault.StepSave)
                "finished" -> failAt(Fault.FinalSave)
            }
            return kept.saveRun(runId, status, state, expectedVersion)
        }

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            failAt(Fault.StepStart)
            return kept.startStep(runId, step, intent, expectedVersion)
        }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            failAt(Fault.StepEnd)
            return kept.completeStep(runId, step, result, expectedVersion)
        }

        override suspend fun now(): Instant {
            failAt(Fault.StoreTime)
            return kept.now()
        }

        override suspend fun loadRun(runId: String): StoredRun? {
            failAt(Fault.StepRead)
            return kept.loadRun(runId)
        }
    }

    /** The same over a store with run leases and run records. */
    private class FailingRecordingStore(private val store: InMemoryExecutionStore, fault: Fault?) :
        FailingStore(store, fault), RunLeases, RunRecords {
        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            failAt(Fault.EventWrite)
            store.appendRunEvent(runId, eventId, event)
        }

        override suspend fun runRecord(runId: String): JsonObject = store.runRecord(runId)
    }

    private val paid = mutableListOf<String>()

    private val step = StepKey("tool-call:0:0", 0)

    /** Asks for the payment until it reads a tool result, then answers; a turn that says hello is answered at once. */
    private fun payingModel() = FakeModel { request ->
        if (request.messages.any { it is Message.ToolOutput || it == Message.User("hello") }) {
            ModelResponse(Message.Assistant("done"))
        } else {
            ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))))
        }
    }

    private fun agent(store: ExecutionStore, history: Checkpointer? = null, asked: FakeModel = payingModel()): Agent<Unit> = createAgent<Unit> {
        model = asked
        maxRetries = 0
        executionStore = store
        checkpointer = history
        tools {
            writeTool<Payment>(
                "pay", "Pays an order.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
            ) { input, _, _ ->
                paid += input.order
                "paid ${input.order}"
            }
        }
    }

    @Test
    fun `a turn whose store call failed keeps its state and its resume pays nothing twice`() = runTest {
        for (records in listOf(false, true)) for (fault in Fault.entries) {
            if (fault == Fault.StepEnd || (fault == Fault.EventWrite && !records)) continue
            paid.clear()
            val kept = InMemoryExecutionStore()
            val failing = if (records) FailingRecordingStore(kept, fault) else FailingStore(kept, fault)
            val name = "$fault, records=$records"

            val thrown = assertFailsWith<DriverFailure>(name) { agent(failing).start("Pay order-7", Unit, "r1", owner = null) }

            assertEquals("the database was restarted", thrown.message, name)
            assertTrue(failing.failed, name)
            assertEquals(RunStatus.Running, kept.loadRun("r1")!!.run.status, name)
            val turn = agent(kept).resume("r1", Unit, owner = null)
            assertEquals("done", assertIs<Turn.Completed>(turn, name).result.text, name)
            assertEquals(listOf("order-7"), paid, name)
            assertEquals(RunStatus.Finished, kept.loadRun("r1")!!.run.status, name)
        }
    }

    @Test
    fun `a write that ran and could not be recorded stays started in a turn that can be reconciled and resumed`() = runTest {
        for (records in listOf(false, true)) {
            paid.clear()
            val clock = MovableClock()
            val kept = InMemoryExecutionStore(clock = clock)
            val failing = if (records) FailingRecordingStore(kept, Fault.StepEnd) else FailingStore(kept, Fault.StepEnd)

            assertFailsWith<DriverFailure> { agent(failing).start("Pay order-7", Unit, "r1", owner = null) }

            assertEquals(RunStatus.Running, kept.loadRun("r1")!!.run.status)
            assertIs<StepRecord.Started>(kept.loadRun("r1")!!.stepRecord(step))
            clock.ahead = Duration.ofHours(1)
            kept.reconcileCompleted("r1", step, "paid order-7")
            assertIs<Turn.Completed>(agent(kept).resume("r1", Unit, owner = null))
            assertEquals(listOf("order-7"), paid)
        }
    }

    /** History under compare-and-set whose first load or save throws. */
    private class FailingHistory(private val atLoad: Boolean) : ConversationStore {
        val kept = InMemoryConversationStore()
        private var failed = false

        private fun fail() {
            if (failed) return
            failed = true
            throw DriverFailure("the database was restarted")
        }

        override suspend fun load(conversationId: String): VersionedConversation {
            if (atLoad) fail()
            return kept.load(conversationId)
        }

        override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
            if (!atLoad) fail()
            return kept.save(conversationId, messages, expectedVersion)
        }
    }

    @Test
    fun `a turn whose conversation could not be loaded or saved keeps its state and its resume saves the answer once`() = runTest {
        for (atLoad in listOf(true, false)) {
            val kept = InMemoryExecutionStore()
            val history = FailingHistory(atLoad)
            val asked = payingModel()
            val talking = agent(kept, ConversationStoreCheckpointer(history), asked)

            val thrown = runCatching { talking.start("hello", Unit, "r1", conversationId = "c", owner = null) }.exceptionOrNull()

            if (atLoad) assertIs<DriverFailure>(thrown) else assertEquals("done", assertIs<CheckpointException>(thrown).result.text)
            assertEquals(RunStatus.Running, kept.loadRun("r1")!!.run.status, "atLoad=$atLoad")
            assertEquals("done", assertIs<Turn.Completed>(talking.resume("r1", Unit, owner = null)).result.text)
            assertEquals(1, asked.requests.size, "atLoad=$atLoad")
            assertEquals(2, history.kept.load("c").messages.size)
            assertEquals(RunStatus.Finished, kept.loadRun("r1")!!.run.status)
        }
    }

    @Test
    fun `the same exception from the model still finishes the turn`() = runTest {
        val kept = InMemoryExecutionStore()
        val failing = createAgent<Unit> {
            model = FakeModel { _ -> throw DriverFailure("not a store") }
            maxRetries = 0
            executionStore = kept
        }

        assertFailsWith<DriverFailure> { failing.start("go", Unit, "r1", owner = null) }

        assertEquals(RunStatus.Finished, kept.loadRun("r1")!!.run.status)
    }
}
