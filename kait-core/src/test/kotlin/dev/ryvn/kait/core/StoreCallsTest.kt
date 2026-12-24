@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class StoreCallsTest {
    @Test
    fun `a call the interface has a default for reaches the store and not the default`() = runBlocking {
        val store = InMemoryExecutionStore()
        store.saveRun("r1", RunStatus.Finished, JsonPrimitive("state"), RunSnapshot.NO_VERSION)

        val listed = StoreCalls(store, StoreFailures()).listRuns(limit = 10, status = RunStatus.Finished)

        assertEquals(store.listRuns(limit = 10), listed)
        assertEquals(1, listed.size)
    }
}
