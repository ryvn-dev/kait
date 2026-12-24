@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StoredRun
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What a turn's state keeps of the request [id] to stop it, whose [ending] is `finish` or `resumable`, once it came to it: at
 * model step [step], at store time [atMs]. The save that holds it marks the request as seen; the next save drops it.
 */
internal class StopSeen(val id: String, val ending: String, val step: Int, val atMs: Long) {
    fun encode(): JsonObject = buildJsonObject {
        put("id", id)
        put("ending", ending)
        put("step", step)
        put("atMs", atMs)
    }

    companion object {
        fun decode(fields: JsonObject): StopSeen {
            val ending = textIn(fields, "ending")
            require(ending == "finish" || ending == "resumable") { "its stop ends as '$ending', which this version does not know" }
            return StopSeen(textIn(fields, "id"), ending, countIn(fields, "step"), countLongIn(fields, "atMs"))
        }
    }
}

/**
 * What the last state of turn [runId], given up from outside at [state], keeps of the request to stop it that is in force; null
 * when it has none or this store takes none.
 */
internal suspend fun ExecutionStore.stopSeen(runId: String, state: JsonElement): StopSeen? =
    (this as? RunStops)?.stopRequest(runId)?.takeIf { it.open }
        ?.let { StopSeen(it.id, it.ending, TurnCheckpoint.stepOf(state).coerceAtLeast(0), now().toEpochMilli()) }

/** The receipt of open child run [open], given up from outside with [code]: what it spent and the writes it made. */
internal suspend fun ExecutionStore.receiptOfAbandoned(open: StoredRun, code: String?): ChildReceipt {
    val state = open.run.state
    val writes = writesOf(open, TurnCheckpoint.stepOf(state)).filter { it.mayHaveTakenEffect }
    return ChildReceipt(completed = false, "", code, TurnCheckpoint.spentIn(open.run.runId, state), writes)
}
