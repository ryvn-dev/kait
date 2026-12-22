@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.finishRun

suspend fun abandonTurn(store: ExecutionStore, runId: String) {
    // region abandon-turn
    store.finishRun(runId)
    // endregion
}
