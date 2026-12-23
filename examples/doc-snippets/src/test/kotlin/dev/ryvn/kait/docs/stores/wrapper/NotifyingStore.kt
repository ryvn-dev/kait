@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.wrapper

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import kotlinx.serialization.json.JsonElement

// region wrapped-store
/** Tells [onFinished] of each run saved as finished and forwards every call, leases and run records included. */
class NotifyingStore(
    private val inner: JdbcExecutionStore,
    private val onFinished: (runId: String) -> Unit,
) : RunRecords by inner, RunLeases {
    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        inner.saveRun(runId, status, state, expectedVersion)
            .also { if (status == RunStatus.Finished) onFinished(runId) }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = inner.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = inner.checkRunLease(runId)
}
// endregion
