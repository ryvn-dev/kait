@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import java.time.Duration
import java.time.Instant

suspend fun deleteOldRuns(store: JdbcExecutionStore) {
    // region delete-finished-runs
    val before = Instant.now().minus(Duration.ofDays(30)) // longer than a client may retry a run id
    do {
        val deleted = store.deleteFinishedRuns(before, limit = 500)
    } while (deleted == 500)
    // endregion
}
