@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.records.RunRecordsContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InMemoryRunRecordsTest : RunRecordsContract() {
    private var store = InMemoryExecutionStore()

    override fun recordStore(): RunRecords {
        store = InMemoryExecutionStore(maxRuns = 3)
        return store
    }

    override fun secondStore(): RunRecords = store

    override fun expireLease(runId: String) = store.endLease(runId)

    override fun leaseNonce(runId: String): String? = store.leaseState(runId)?.second

    override suspend fun fillRecord(runId: String, room: Int) {
        val left = MAX_RUN_EVENTS.toInt() - events(store.runRecord(runId)).size - room
        repeat(left) { store.appendRunEvent(runId, UUID.randomUUID().toString(), started()) }
    }

    @Test
    fun `a full record refuses the change that would record one more event, except the finish`() = runBlocking {
        val store = recordStore() as InMemoryExecutionStore
        val v = store.saveRun("full", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        repeat(MAX_RUN_EVENTS.toInt() - 1) { store.appendRunEvent("full", UUID.randomUUID().toString(), started()) }
        assertFailsWith<IllegalStateException> { store.startStep("full", StepKey("charge", 1), state, v) }
        assertFailsWith<IllegalStateException> { store.saveRun("full", RunStatus.Running, state, v) }
        assertFailsWith<IllegalStateException> { store.appendRunEvent("full", UUID.randomUUID().toString(), started()) }
        assertEquals(v, store.loadRun("full")!!.run.version)
        assertEquals(emptyList(), store.loadRun("full")!!.steps)
        assertEquals(JsonPrimitive(MAX_RUN_EVENTS - 1), store.runRecord("full")["through"])
        store.saveRun("full", RunStatus.Finished, state, v)
        assertEquals(JsonPrimitive(MAX_RUN_EVENTS), store.runRecord("full")["through"])
    }

    @Test
    fun `an evicted run takes its record along`() = runBlocking {
        val store = recordStore() as InMemoryExecutionStore
        val v = store.saveRun("gone", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.saveRun("gone", RunStatus.Finished, state, v)
        repeat(3) { store.saveRun("other-$it", RunStatus.Running, state, RunSnapshot.NO_VERSION) }
        assertEquals(ExecutionConflictReason.RunNotFound, assertFailsWith<ExecutionConflictException> { store.runRecord("gone") }.reason)
    }

    @Test
    fun `a store of a user that keeps no configurations says so instead of answering that there are none`() = runBlocking {
        val kept = recordStore()
        val older = object : ExecutionStore by kept, RunRecords {
            override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)

            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) = kept.appendRunEvent(runId, eventId, event)
        }
        older.saveRun("trip", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val refused = assertFailsWith<KaitConfigurationException> { older.runConfigurations("trip") }
        assertEquals("KAIT-E246", refused.code)
        assertTrue("runConfigurations" in refused.message!!, refused.message)
    }

    private val state = JsonObject(emptyMap())

    private fun started() = runEvent("model.started", buildJsonObject { put("call", UUID.randomUUID().toString()); put("step", 0) })
}
