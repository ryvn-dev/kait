@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class EvictedRunResumeTest {
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    /** Holds every tool call of the agent it is given to just before its handler, until [release] completes. */
    private class HoldBeforeHandler : AgentMiddleware<Customer> {
        val reached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Customer,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult {
            reached.complete(Unit)
            release.await()
            return handler(request)
        }
    }

    @Test
    fun `a resumer whose run finished and was evicted meanwhile gets RunNotFound and never runs the write again`() = runBlocking {
        withTimeout(30.seconds) {
            val store = InMemoryExecutionStore(maxRuns = 2)
            val script = TurnScript(calls(book("c1")))
            // Two resumes are in flight only for a turn that has no lease, as one that an earlier version started.
            val paused = assertIs<Turn.AwaitingApproval>(
                desk.agent(script.model(), store.withoutLeases()).start("Book it", context = alice, runId = "r1", owner = aliceOwner),
            )
            store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
            val hold = HoldBeforeHandler()

            // 1. Two resumes are in flight; the second waits just before its write's handler.
            val second = async { runCatching { desk.agent(script.model(), store, use = listOf(hold)).resume("r1", alice, aliceOwner) } }
            hold.reached.await()
            // 2. The first runs the write and finishes the turn.
            assertIs<Turn.Completed>(desk.agent(script.model(), store).resume("r1", alice, aliceOwner))
            assertEquals(listOf("book hotel-1"), desk.ops)
            // 3. The finished run is evicted to make room for others.
            store.saveRun("other-1", RunStatus.Finished, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
            store.saveRun("other-2", RunStatus.Finished, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
            assertNull(store.loadRun("r1"))
            // 4. The second goes on, holding a version of the run that is gone.
            hold.release.complete(Unit)
            val outcome = second.await()

            // 5. It neither creates the run again nor runs the write a second time.
            assertEquals(listOf("book hotel-1"), desk.ops)
            assertNull(store.loadRun("r1"))
            val refused = assertIs<ExecutionConflictException>(outcome.exceptionOrNull())
            assertEquals(ExecutionConflictReason.RunNotFound, refused.reason)
        }
    }

    @Test
    fun `a run id used again after its finished run was evicted never gets a version the evicted run had`() = runBlocking {
        val store = InMemoryExecutionStore(maxRuns = 1)
        var version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("first"), RunSnapshot.NO_VERSION)
        val first = mutableListOf(version)
        repeat(3) { version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("step $it"), version).also(first::add) }
        first += store.saveRun("r1", RunStatus.Finished, JsonPrimitive("done"), version)
        store.saveRun("other", RunStatus.Finished, JsonPrimitive("other"), RunSnapshot.NO_VERSION)
        assertNull(store.loadRun("r1"))

        var again = store.saveRun("r1", RunStatus.Running, JsonPrimitive("again"), RunSnapshot.NO_VERSION)
        val second = mutableListOf(again)
        repeat(first.size) { again = store.saveRun("r1", RunStatus.Running, JsonPrimitive("again $it"), again).also(second::add) }

        assertEquals(emptySet(), first.toSet() intersect second.toSet())
        for (stale in first) {
            val conflict = kotlin.runCatching { store.startStep("r1", StepKey("book", 1), JsonPrimitive("intent"), stale) }
                .exceptionOrNull()
            assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(conflict).reason)
        }
        assertTrue(store.loadRun("r1")!!.steps.isEmpty())
    }
}
