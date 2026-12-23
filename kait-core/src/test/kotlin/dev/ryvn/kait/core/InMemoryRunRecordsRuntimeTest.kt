@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.records.RunRecordsRuntimeContract
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.util.UUID

class InMemoryRunRecordsRuntimeTest : RunRecordsRuntimeContract() {
    private var store = InMemoryExecutionStore()

    override fun runtimeStore(): RunRecords {
        store = InMemoryExecutionStore()
        return store
    }

    override fun reopenedStore(): RunRecords = store

    override suspend fun fillRecord(runId: String, room: Int) {
        val filler = buildJsonObject {
            put("v", 1)
            put("kind", "error.raised")
            putJsonObject("data") { put("code", "KAIT-E104") }
            putJsonObject("refs") {}
        }
        val left = MAX_RUN_EVENTS.toInt() - store.runRecord(runId)["events"]!!.jsonArray.size - room
        repeat(left) { store.appendRunEvent(runId, UUID.randomUUID().toString(), filler) }
    }
}
