@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds

/** Read steps of a run that has an owner, its run lease, and of one that has none. */
class ReadStepLeaseTest {
    private val blocks = AtomicInteger()
    private val step = StepKey("outline", 1)
    private val agent = createAgent { model = FakeModel.scripted("unused") }

    private fun store(watchdogMillis: Long = 59_000, renewMillis: Long = 10_000) = InMemoryExecutionStore().apply {
        leaseTiming = LeaseTiming(60_000, renewMillis.milliseconds, watchdogMillis.milliseconds)
    }

    @Test
    fun `under a lease that ended the block is not run and no recorded result is returned`() = runBlocking<Unit> {
        val store = store()
        val refusals = store.withRunLease("r1") {
            agent.runScope(store, "r1") {
                readStep<String>("outline", 1, boundTo = "x") { blocks.incrementAndGet(); "outlined" }
                store.endLease("r1")
                listOf(
                    assertFailsWith<ExecutionConflictException> { readStep<String>("outline", 1, boundTo = "x") { blocks.incrementAndGet(); "again" } },
                    assertFailsWith<ExecutionConflictException> { readStep<String>("sources", 1, boundTo = "x") { blocks.incrementAndGet(); "found" } },
                )
            }
        }

        refusals.forEach { assertEquals(ExecutionConflictReason.StaleVersion, it.reason) }
        assertEquals(1, blocks.get())
        assertEquals(listOf(step), store.loadRun("r1")!!.steps.map { it.step })
    }

    @Test
    fun `a lease that ends between two attempts stops the step before the next one`() = runBlocking<Unit> {
        val store = store()
        val lost = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("r1") {
                agent.runScope(store, "r1") {
                    readStep<String>("outline", 1, boundTo = "x", retry = ToolRetryPolicy.Transient(3, initialBackoff = 1.milliseconds)) {
                        blocks.incrementAndGet()
                        store.endLease("r1")
                        throw IOException("reset")
                    }
                }
            }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertEquals(1, blocks.get())
        assertEquals(emptyList(), store.loadRun("r1")!!.steps)
    }

    @Test
    fun `a worker whose lease ended does not store what its block returned, and the next owner's result stands`() = runBlocking<Unit> {
        val store = store()
        val notStored = assertFailsWith<ReadStepNotStoredException> {
            store.withRunLease("r1") {
                agent.runScope(store, "r1") {
                    readStep<String>("outline", 1, boundTo = "x") { store.endLease("r1"); "late" }
                }
            }
        }
        assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(notStored.cause).reason)
        assertEquals(emptyList(), store.loadRun("r1")!!.steps)

        val next = store.withRunLease("r1") {
            agent.runScope(store, "r1") { readStep<String>("outline", 1, boundTo = "x") { "outlined" } }
        }
        assertEquals("outlined", next)
        assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(step))
    }

    @Test
    fun `a lease lost during the block cancels it and records nothing`() = runBlocking<Unit> {
        val store = store(watchdogMillis = 300, renewMillis = 60_000)
        val lost = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("r1") {
                agent.runScope(store, "r1") { readStep<String>("outline", 1, boundTo = "x") { awaitCancellation() } }
            }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertNull(store.loadRun("r1")!!.stepRecord(step))
    }

    @Test
    fun `the record of a finished leased run is read without a lease`() = runBlocking<Unit> {
        val store = store()
        store.withRunLease("r1") {
            agent.runScope(store, "r1") {
                readStep<String>("outline", 1, boundTo = "x") { "outlined" }
            }
            store.saveRun("r1", RunStatus.Finished, JsonObject(emptyMap()), store.loadRun("r1")!!.run.version)
        }

        assertEquals("outlined", agent.runScope(store, "r1") { readStep<String>("outline", 1, boundTo = "x") { error("must not run") } })
    }

    @Test
    fun `without a lease two workers may both run the block, and the end stored first is the one that stays`() = runBlocking<Unit> {
        val store = InMemoryExecutionStore()
        val otherProcess = object : ExecutionStore by store {}
        val late = assertFailsWith<ReadStepNotStoredException> {
            agent.runScope(store, "r1") {
                readStep<String>("outline", 1, boundTo = "x") {
                    blocks.incrementAndGet()
                    this@runBlocking.async {
                        agent.runScope(otherProcess, "r1") { readStep<String>("outline", 1, boundTo = "x") { blocks.incrementAndGet(); "first" } }
                    }.await()
                    "second"
                }
            }
        }

        assertIs<ExecutionConflictException>(late.cause)
        assertEquals(2, blocks.get())
        assertEquals("first", agent.runScope(store, "r1") { readStep<String>("outline", 1, boundTo = "x") { error("must not run") } })
    }
}
