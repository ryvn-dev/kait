@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/** A durable step inside another one that stays started, however it ended, keeps the outer one from being recorded completed. */
class InnerStepLeftStartedTest {
    private val memory = InMemoryExecutionStore()
    private val outer = StepKey("order", 1)
    private val inner = StepKey("ship", 1)
    private val agent = createAgent { model = FakeModel.scripted("unused") }
    private val shipped = CopyOnWriteArrayList<String>()

    /** Runs the outer step, whose block catches whatever the inner one [ends] with. */
    private suspend fun outerStep(
        runId: String,
        store: ExecutionStore = memory,
        version: Int = 1,
        ends: suspend KaitRunScope<Unit>.() -> String,
    ): Throwable? = runCatching {
        agent.runScope(store, runId) {
            durableStep<String>("order", version, boundTo = "order-7") { runCatching { ends() }.getOrDefault("not confirmed") }
        }
    }.exceptionOrNull()

    private suspend fun assertBothStarted(runId: String, thrown: Throwable?, outer: StepKey = this.outer) {
        assertIs<UnknownToolOutcomeException>(thrown, "$runId: $thrown")
        assertEquals(setOf(outer, inner), memory.loadRun(runId)!!.outcomeUnknown.map { it.step }.toSet(), runId)
    }

    @Test
    fun `a time limit of the block around an inner step leaves both started`() = runBlocking {
        val thrown = outerStep("limited") {
            withTimeoutOrNull(20.milliseconds) {
                durableStep<String>("ship", 1, boundTo = "order-7") {
                    shipped += "order-7"
                    awaitCancellation()
                }
            } ?: "gave up"
        }

        assertBothStarted("limited", thrown)
        assertEquals(1, shipped.size)
    }

    @Test
    fun `an inner step whose end the store refuses leaves both started`() = runBlocking {
        for (fails in listOf(false, true)) {
            val runId = "refused-$fails"
            fun refusal(step: StepKey) = ExecutionConflictException(runId, ExecutionConflictReason.StaleVersion, step = step)
            val refusing = object : ExecutionStore by memory {
                override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                    if (step == inner) throw refusal(step) else memory.completeStep(runId, step, result, expectedVersion)

                override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
                    if (step == inner) throw refusal(step) else memory.failStep(runId, step, error, expectedVersion)
            }
            val thrown = outerStep(runId, refusing) {
                durableStep<String>("ship", 1, boundTo = "order-7") { if (fails) throw ToolException("ship", "The depot is closed.") else "shipped" }
            }

            assertBothStarted(runId, thrown)
        }
    }

    @Test
    fun `an inner step an earlier worker left started keeps a new outer step started`() = runBlocking {
        val lost = runCatching {
            agent.runScope(memory, "found") {
                durableStep<String>("ship", 1, boundTo = "order-7") { throw IOException("connection reset") }
            }
        }.exceptionOrNull()
        assertIs<UnknownToolOutcomeException>(lost)

        val thrown = outerStep("found", version = 2) { durableStep<String>("ship", 1, boundTo = "order-7") { "shipped again" } }

        assertBothStarted("found", thrown, outer = StepKey("order", 2))
        assertEquals(emptyList(), shipped)
    }

    @Test
    fun `an inner step that was recorded failed or completed lets the outer one complete`() = runBlocking {
        val refused = outerStep("failed") { durableStep<String>("ship", 1, boundTo = "order-7") { throw ToolException("ship", "The depot is closed.") } }
        val done = outerStep("completed") { durableStep<String>("ship", 1, boundTo = "order-7") { "shipped" } }

        assertEquals(listOf(null, null), listOf(refused, done))
        for (runId in listOf("failed", "completed")) {
            assertIs<StepRecord.Completed>(memory.loadRun(runId)!!.stepRecord(outer), runId)
            memory.finishRun(runId)
        }
    }
}
