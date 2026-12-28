@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** The record of a turn says that it is done only once the save that finishes the run is stored. */
class TurnRecordEndTest {
    /** [kept] whose finishing save fails while it is [down], and whose events then fail too when [events] does. */
    private class FailingEnd(private val kept: InMemoryExecutionStore, private val events: Boolean) :
        ExecutionStore by kept, RunLeases, RunRecords {
        var down = true
        private var ending = false

        private fun lost(runId: String): Nothing =
            throw StoreConnectionException(runId, null, "The connection was lost.", IOException("reset"))

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            if (down && status == RunStatus.Finished) {
                ending = true
                lost(runId)
            }
            return kept.saveRun(runId, status, state, expectedVersion)
        }

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            if (down && ending && events) lost(runId)
            kept.appendRunEvent(runId, eventId, event)
        }

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = kept.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = kept.checkRunLease(runId)

        override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)
    }

    private fun agent(store: ExecutionStore, vararg steps: FakeStep): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(*steps)
        maxRetries = 0
        executionStore = store
    }

    private suspend fun RunRecords.kinds(): List<String> =
        runRecord("r1").getValue("events").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }

    /** What the record's summary says: its status and what to do next. */
    private suspend fun RunRecords.said(): Pair<String, String> = runRecord("r1").getValue("summary").jsonObject.let {
        it.getValue("status").jsonPrimitive.content to it.getValue("next").jsonPrimitive.content
    }

    @Test
    fun `a turn whose finishing save fails is recorded as one to resume, also when the failure cannot be recorded`() = runBlocking {
        for ((events, status) in listOf(false to "failed", true to "incomplete")) {
            val store = FailingEnd(InMemoryExecutionStore(), events)

            assertFailsWith<StoreConnectionException> { agent(store, FakeStep.reply("done")).start("Hi", "r1", owner = null) }

            assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
            assertEquals(status to "resume", store.said(), "events fail: $events")

            store.down = false
            assertIs<Turn.Completed>(agent(store, FakeStep.reply("done")).resume("r1", owner = null))
            assertEquals("finished" to "done", store.said())
        }
    }

    @Test
    fun `a turn that completes is recorded by the save that finishes it, and one that fails for good also by its failure`() = runBlocking {
        val completed = InMemoryExecutionStore()
        assertIs<Turn.Completed>(agent(completed, FakeStep.reply("done")).start("Hi", "r1", owner = null))
        assertEquals(listOf("model.completed", "run.finished"), completed.kinds().takeLast(2))

        val failed = InMemoryExecutionStore()
        assertFailsWith<ProviderException> { agent(failed, FakeStep.error(ProviderException(400, "bad request"))).start("Hi", "r1", owner = null) }
        assertEquals(listOf("run.failed", "run.finished"), failed.kinds().takeLast(2))
        assertEquals("finished" to "done", failed.said())
    }
}
