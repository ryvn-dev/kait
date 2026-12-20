@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryExecutionStoreBoundsTest {
    private val state = JsonPrimitive("state")

    @Test
    fun `a full store evicts the least recently used finished run first`() = runTest {
        val store = InMemoryExecutionStore(maxRuns = 2)
        val done = store.saveRun("done", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.saveRun("done", RunStatus.Finished, state, done)
        store.saveRun("running", RunStatus.Running, state, RunSnapshot.NO_VERSION)

        store.saveRun("new", RunStatus.Running, state, RunSnapshot.NO_VERSION)

        assertNull(store.loadRun("done"))
        assertNotNull(store.loadRun("running"))
        assertNotNull(store.loadRun("new"))
    }

    @Test
    fun `a store full of unfinished runs refuses a new run instead of forgetting an unknown outcome`() = runTest {
        val store = InMemoryExecutionStore(maxRuns = 1)
        val created = store.saveRun("waiting", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val started = store.startStep("waiting", StepKey("book", 1), state, created)

        val failure = assertFailsWith<IllegalStateException> {
            store.saveRun("new", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        }

        assertTrue(failure.message!!.contains("raise maxRuns"), failure.message)
        assertEquals(listOf(StepKey("book", 1)), store.loadRun("waiting")!!.outcomeUnknown.map { it.step })
        assertEquals(started, store.loadRun("waiting")!!.run.version)
        assertNull(store.loadRun("new"))
    }

    @Test
    fun `a run at its step or approval bound refuses a new record and keeps its version`() = runTest {
        val store = InMemoryExecutionStore(maxStepsPerRun = 1, maxApprovalsPerRun = 1)
        val created = store.saveRun("r1", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val started = store.startStep("r1", StepKey("a", 1), state, created)
        val binding = ApprovalBinding("r1", StepKey("a", 1), "book", "sha256:0", "alice", "acme", "v1")
        val requested = store.requestApproval("r1", "ap-1", binding, Instant.now().plusSeconds(600), started)

        assertFailsWith<IllegalStateException> { store.startStep("r1", StepKey("b", 1), state, requested) }
        assertFailsWith<IllegalStateException> {
            store.requestApproval("r1", "ap-2", binding, Instant.now().plusSeconds(600), requested)
        }

        assertEquals(requested, store.loadRun("r1")!!.run.version)
        val completed = store.completeStep("r1", StepKey("a", 1), state, requested)
        assertEquals(completed, store.loadRun("r1")!!.run.version)
    }
}
