@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class MoreStepResult(val value: String)

class DurableStepMoreTest {
    private fun agent() = createAgent { model = FakeModel.scripted("x") }

    @Test
    fun `bumping the step version runs the block again and keeps the old record`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        agent().runScope(store, "r") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { runs++; MoreStepResult("v1") }
        }
        val second = agent().runScope(store, "r") {
            durableStep<MoreStepResult>("book", 2, boundTo = "book") { runs++; MoreStepResult("v2") }
        }
        assertEquals("v2", second.value)
        assertEquals(2, runs)
        val stored = store.loadRun("r")!!
        assertTrue(stored.stepRecord(StepKey("book", 1)) is StepRecord.Completed)
        assertTrue(stored.stepRecord(StepKey("book", 2)) is StepRecord.Completed)
    }

    @Test
    fun `same step id in different runs is independent`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        agent().runScope(store, "run-a") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { runs++; MoreStepResult("a") }
        }
        val other = agent().runScope(store, "run-b") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { runs++; MoreStepResult("b") }
        }
        assertEquals("b", other.value)
        assertEquals(2, runs)
    }

    @Test
    fun `one hundred sequential steps complete in order`() = runTest {
        val store = InMemoryExecutionStore()
        val order = mutableListOf<Int>()
        agent().runScope(store, "r") {
            for (i in 1..100) {
                durableStep<MoreStepResult>("step-$i", 1, boundTo = "step-$i") {
                    order += i
                    MoreStepResult("$i")
                }
            }
        }
        assertEquals((1..100).toList(), order)
        assertEquals(100, store.loadRun("r")!!.steps.size)
    }

    @Test
    fun `durable step without a store fails naming the fix`() = runTest {
        val error = assertFailsWith<KaitConfigurationException> {
            agent().runScope {
                durableStep<MoreStepResult>("book", 1, boundTo = "book") { MoreStepResult("x") }
            }
        }
        assertEquals("KAIT-E210", error.code)
    }

    @Test
    fun `changing the result type without a version bump fails loudly`() = runTest {
        val store = InMemoryExecutionStore()
        agent().runScope(store, "r") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { MoreStepResult("done") }
        }
        var runs = 0
        val error = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, "r") {
                durableStep<Int>("book", 1, boundTo = "book") { runs++; 42 }
            }
        }
        assertEquals("KAIT-E132", error.code)
        assertEquals(0, runs)
    }

    @Test
    fun `two scopes racing one step run the block at most once`() = runTest {
        val store = InMemoryExecutionStore()
        var runs = 0
        val gate = CompletableDeferred<Unit>()
        val first = async {
            runCatching {
                agent().runScope(store, "r") {
                    durableStep<MoreStepResult>("book", 1, boundTo = "book") {
                        runs++
                        gate.await()
                        MoreStepResult("booked")
                    }
                }
            }
        }
        testScheduler.runCurrent()
        val second = runCatching {
            agent().runScope(store, "r") {
                durableStep<MoreStepResult>("book", 1, boundTo = "book") {
                    runs++
                    MoreStepResult("again")
                }
            }
        }
        gate.complete(Unit)
        first.await()
        assertEquals(1, runs)
        assertTrue(
            second.isFailure || second.getOrNull()?.value == "booked",
            "second scope must not run the block: $second",
        )
    }

    @Test
    fun `completed step result survives a new agent instance on the same store`() = runTest {
        val store = InMemoryExecutionStore()
        agent().runScope(store, "r") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { MoreStepResult("kept") }
        }
        var runs = 0
        val again = agent().runScope(store, "r") {
            durableStep<MoreStepResult>("book", 1, boundTo = "book") { runs++; MoreStepResult("rerun") }
        }
        assertEquals("kept", again.value)
        assertEquals(0, runs)
    }
}
