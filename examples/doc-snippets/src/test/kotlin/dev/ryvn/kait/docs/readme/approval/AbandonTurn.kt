@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import kotlinx.serialization.json.JsonObject

suspend fun abandonTurn(store: ExecutionStore, runId: String) {
    // region abandon-turn
    val run = store.loadRun(runId)?.run
    if (run != null && run.status != RunStatus.Finished) {
        store.saveRun(runId, RunStatus.Finished, JsonObject(emptyMap()), run.version)
    }
    // endregion
}
