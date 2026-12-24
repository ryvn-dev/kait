@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.ExecutionStoreContract
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertIs

class InMemoryExecutionStoreContractTest : ExecutionStoreContract() {
    override fun createStore(clock: Clock): ExecutionStore = InMemoryExecutionStore(clock = clock)

    /** Fills the store with finished runs until the least recently used one, [runId], is evicted. */
    override fun removeFinishedRun(store: ExecutionStore, runId: String): Boolean = runBlocking {
        val memory = store as InMemoryExecutionStore
        repeat(memory.maxRuns) { memory.saveRun("filler-$it", RunStatus.Finished, JsonPrimitive("filler"), RunSnapshot.NO_VERSION) }
        true
    }

    @Test
    fun `the store takes requests to stop a run`() {
        assertIs<RunStops>(InMemoryExecutionStore())
    }

    @Test
    fun `a started step records the store clock's instant as startedAt`(): Unit = runBlocking {
        val at = Instant.parse("2026-03-01T10:15:30.123456789Z")
        val store = InMemoryExecutionStore(clock = Clock.fixed(at, ZoneOffset.UTC))
        val version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION)
        store.startStep("r1", StepKey("book", 1), JsonPrimitive("intent"), version)

        assertEquals(listOf(at), store.loadRun("r1")!!.outcomeUnknown.map { it.startedAt })
    }
}
