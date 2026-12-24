@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.boundToHash
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.durableStepIntent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class StepResult(val value: String)

class DurableStepTest {
    private fun agent() = createAgent { model = FakeModel.scripted("x") }

    @Test fun `a scope creates a missing run with an empty object state and its steps never change the state`() = runTest {
        val store = InMemoryExecutionStore()
        agent().runScope(store, "fresh") { durableStep<StepResult>("search", 1, boundTo = "search") { StepResult("found") } }
        val own = JsonArray(listOf(JsonPrimitive("cart")))
        store.saveRun("owned", RunStatus.Waiting, own, RunSnapshot.NO_VERSION)
        agent().runScope(store, "owned") { durableStep<StepResult>("search", 1, boundTo = "search") { StepResult("found") } }

        val fresh = store.loadRun("fresh")!!.run
        assertEquals(JsonObject(emptyMap()), fresh.state)
        assertEquals(RunStatus.Running, fresh.status)
        val owned = store.loadRun("owned")!!.run
        assertEquals(own, owned.state)
        assertEquals(RunStatus.Waiting, owned.status)
    }

    @Test fun `a run at rest is running while a scope makes a step in it, and rests again after the scope`() = runTest {
        for (fails in listOf(false, true)) {
            val store = InMemoryExecutionStore()
            store.saveRun("r1", RunStatus.Waiting, JsonPrimitive("cart"), RunSnapshot.NO_VERSION)
            val during = mutableListOf<RunStatus>()

            runCatching {
                agent().runScope(store, "r1") {
                    readStep<StepResult>("look", 1, boundTo = "look") { during += store.loadRun("r1")!!.run.status; StepResult("seen") }
                    durableStep<StepResult>("search", 1, boundTo = "search") { during += store.loadRun("r1")!!.run.status; StepResult("found") }
                    check(!fails)
                }
            }

            assertEquals(listOf(RunStatus.Running, RunStatus.Running), during)
            assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)
        }
    }

    @Test fun `completed step is not re-run by a second scope on the same run id`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        val first = agent().runScope(store, "run-1") {
            durableStep<StepResult>("search", 1, boundTo = "search") { runs++; StepResult("found") }
        }
        val second = agent().runScope(store, "run-1") {
            durableStep<StepResult>("search", 1, boundTo = "search") { runs++; StepResult("again") }
        }
        assertEquals(StepResult("found"), first)
        assertEquals(StepResult("found"), second)
        assertEquals(1, runs)
    }

    @Test fun `step left started yields unknown outcome and never runs again`() = runTest {
        val store = InMemoryExecutionStore()
        val version = store.saveRun("run-2", RunStatus.Running, kotlinx.serialization.json.JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        store.startStep("run-2", StepKey("book", 1), durableStepIntent("book", 1, boundToHash(JsonPrimitive("book"))), version)
        var runs = 0
        val failure = assertFailsWith<ExecutionConflictException> {
            agent().runScope(store, "run-2") {
                durableStep<StepResult>("book", 1, boundTo = "book") { runs++; StepResult("booked") }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, failure.reason)
        assertEquals(RunOutcome.UnknownOutcome, failure.outcome)
        assertEquals(0, runs)
    }

    @Test fun `failed step rethrows the recorded failure without running again`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        assertFailsWith<ToolException> {
            agent().runScope(store, "run-3") {
                durableStep<StepResult>("pay", 1, boundTo = "pay") { runs++; throw ToolException("pay", "declined") }
            }
        }
        val failure = assertFailsWith<DurableStepFailedException> {
            agent().runScope(store, "run-3") {
                durableStep<StepResult>("pay", 1, boundTo = "pay") { runs++; StepResult("paid") }
            }
        }
        assertEquals("KAIT-E127", failure.code)
        assertEquals("run-3", failure.runId)
        assertEquals(StepKey("pay", 1), failure.step)
        assertEquals("KAIT-E104: declined", failure.recordedMessage)
        assertEquals(1, runs)
    }

    @Test fun `only a Kait exception has its message recorded, with its code`() = runTest {
        val store = InMemoryExecutionStore()
        val failures = listOf(
            "private" to IllegalArgumentException("no such guest: Ada Lovelace"),
            "authored" to ToolException("pay", "The card was declined."),
        )
        for ((step, thrown) in failures) {
            assertFailsWith<Exception> {
                agent().runScope(store, "run-text") { durableStep<StepResult>(step, 1, boundTo = step) { throw thrown } }
            }
        }
        val stored = store.loadRun("run-text")!!
        assertTrue(stored.stepRecord(StepKey("private", 1)) is StepRecord.Started)
        assertFalse("Ada Lovelace" in stored.steps.toString() + store.runRecord("run-text"), "a record quotes the failure")
        assertEquals(
            """{"v":1,"type":"dev.ryvn.kait.ToolException","code":"KAIT-E104","message":"KAIT-E104: The card was declined."}""",
            (stored.stepRecord(StepKey("authored", 1)) as StepRecord.Failed).error.toString(),
        )
        val replayed = assertFailsWith<DurableStepFailedException> {
            agent().runScope(store, "run-text") { durableStep<StepResult>("authored", 1, boundTo = "authored") { StepResult("paid") } }
        }
        assertEquals("KAIT-E104: The card was declined.", replayed.recordedMessage)
    }

    @Test fun `stale version gives E126`() = runTest {
        val store = InMemoryExecutionStore()
        val gate = CompletableDeferred<Unit>()
        val slow = async {
            runCatching {
                agent().runScope(store, "run-4") {
                    durableStep<StepResult>("slow", 1, boundTo = "slow") { gate.await(); StepResult("slow") }
                }
            }
        }
        testScheduler.runCurrent()
        agent().runScope(store, "run-4") {
            durableStep<StepResult>("other", 1, boundTo = "other") { StepResult("other") }
        }
        gate.complete(Unit)
        val failure = slow.await().exceptionOrNull()
        assertTrue(failure is ExecutionConflictException, "expected E126, got $failure")
        assertEquals("KAIT-E126", (failure as ExecutionConflictException).code)
    }

    @Test fun `cancellation mid-block leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val gate = CompletableDeferred<Unit>()
        val job = launch {
            agent().runScope(store, "run-5") {
                durableStep<StepResult>("wait", 1, boundTo = "wait") { gate.await(); StepResult("done") }
            }
        }
        testScheduler.runCurrent()
        job.cancel()
        job.join()
        val stored = store.loadRun("run-5")
        assertTrue(stored?.stepRecord(StepKey("wait", 1)) is StepRecord.Started)
    }
}
