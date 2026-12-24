@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StoreCallsTest {
    @Test
    fun `a call the interface has a default for reaches the store and not the default`() = runBlocking {
        val store = InMemoryExecutionStore()
        store.saveRun("r1", RunStatus.Finished, JsonPrimitive("state"), RunSnapshot.NO_VERSION)

        val listed = StoreCalls(store, StoreFailures()).listRuns(limit = 10, status = RunStatus.Finished)

        assertEquals(store.listRuns(limit = 10), listed)
        assertEquals(1, listed.size)
    }

    @Test
    fun `the whole output of a step is read from the store, which keeps it apart`() = runBlocking {
        val store = InMemoryExecutionStore()
        val step = StepKey("search", 1)
        val end = buildJsonObject {
            put("v", 1); put("outcome", "completed"); put("text", "all")
            put("full", buildJsonObject { put("length", 9); put("sha256", "hash"); put("text", "all of it") })
        }
        store.completeStep("r1", step, end, store.saveRun("r1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION))

        assertEquals("all of it", StoreCalls(store, StoreFailures()).stepOutput("r1", step))
    }

    @Test
    fun `a store that forwards every other call says it does not read the output its store keeps`() = runBlocking {
        val store = InMemoryExecutionStore()
        val step = StepKey("search", 1)
        val full = buildJsonObject { put("length", 9); put("sha256", "hash"); put("text", "all of it") }
        val end = buildJsonObject { put("v", 1); put("outcome", "completed"); put("text", "all"); put("full", full) }
        store.completeStep("r1", step, end, store.saveRun("r1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION))
        val forwarding = object : ExecutionStore by store {
            override suspend fun stepOutput(runId: String, step: StepKey): String? = super<ExecutionStore>.stepOutput(runId, step)
        }

        val refused = assertFailsWith<KaitConfigurationException> { forwarding.stepOutput("r1", step) }

        assertEquals("KAIT-E251", refused.code)
        assertContains(refused.message.orEmpty(), "step 'search' version 1 of run 'r1'", ignoreCase = true)
        assertEquals(null, forwarding.stepOutput("r1", StepKey("other", 1)))
    }
}
