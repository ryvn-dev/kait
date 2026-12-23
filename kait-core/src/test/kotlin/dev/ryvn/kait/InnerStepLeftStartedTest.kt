@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** A durable step inside another one that stays started, however it ended, keeps the outer one from being recorded completed. */
class InnerStepLeftStartedTest {
    @Serializable
    private data class Parcel(val order: String)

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
    fun `an inner step whose start was stored though the store failed leaves both started`() = runBlocking {
        for (scope in listOf("own", "another run's")) for (cancelled in listOf(false, true)) {
            val runId = "start-$scope-$cancelled"
            val innerRun = if (scope == "own") runId else "$runId-inner"
            val losing = object : ExecutionStore by memory {
                override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                    memory.startStep(runId, step, intent, expectedVersion).also {
                        if (step == inner) if (cancelled) awaitCancellation() else throw IOException("connection reset")
                    }
            }
            val ship: suspend KaitRunScope<Unit>.() -> String = {
                durableStep<String>("ship", 1, boundTo = "order-7") { "shipped".also { shipped += it } }
            }
            val thrown = outerStep(runId, losing) {
                withTimeoutOrNull(if (cancelled) 20.milliseconds else 1.minutes) {
                    if (innerRun == runId) ship() else agent.runScope(losing, innerRun) { ship() }
                } ?: "gave up"
            }

            assertIs<UnknownToolOutcomeException>(thrown, "$runId: $thrown")
            assertIs<StepRecord.Started>(memory.loadRun(runId)!!.stepRecord(outer), runId)
            assertIs<StepRecord.Started>(memory.loadRun(innerRun)!!.stepRecord(inner), runId)
            assertEquals(emptyList(), shipped, runId)
        }
    }

    @Test
    fun `an approved call whose start was stored though the store failed leaves the step around it started`() = runBlocking {
        val losing = object : ExecutionStore by memory {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                memory.startStep(runId, step, intent, expectedVersion).also { if (step == inner) throw IOException("connection reset") }
        }
        val shipping = createAgent {
            model = FakeModel.scripted("unused")
            tools {
                writeTool<Parcel>("ship", "Ships an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> it.order }) { it, _, _ ->
                    "shipped".also { _ -> shipped += it.order }
                }
            }
        }
        suspend fun KaitRunScope<Unit>.ship() = callAfterApproval(
            "ship", 1, "ship", buildJsonObject { put("order", "order-7") }, principal = "ana", tenant = "acme", domainVersion = "1",
            expiresAt = Instant.now().plusSeconds(3_600),
        )
        val waiting = assertIs<ApprovalCall.Waiting>(shipping.runScope(memory, "ship") { ship() })
        memory.decideApproval("ship", waiting.approval.approvalId, approved = true, decidedBy = "bo")

        val thrown = runCatching {
            shipping.runScope(memory, "order") {
                durableStep<String>("order", 1, boundTo = "order-7") {
                    runCatching { shipping.runScope(losing, "ship") { ship() } }.fold({ "shipped" }, { "not confirmed" })
                }
            }
        }.exceptionOrNull()

        assertIs<UnknownToolOutcomeException>(thrown, "$thrown")
        assertIs<StepRecord.Started>(memory.loadRun("order")!!.stepRecord(outer))
        assertIs<StepRecord.Started>(memory.loadRun("ship")!!.stepRecord(inner))
        assertEquals(emptyList(), shipped)
    }

    @Test
    fun `an inner step whose start was not stored lets the outer one complete`() = runBlocking {
        val failures = mapOf(
            "refused" to ExecutionConflictException("refused", ExecutionConflictReason.StaleVersion, step = inner),
            "lost" to IOException("connection reset"),
        )
        for ((runId, failure) in failures) {
            val failing = object : ExecutionStore by memory {
                override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
                    if (step == inner) throw failure else memory.startStep(runId, step, intent, expectedVersion)
            }

            assertEquals(null, outerStep(runId, failing) { durableStep<String>("ship", 1, boundTo = "order-7") { "shipped" } }, runId)
            assertIs<StepRecord.Completed>(memory.loadRun(runId)!!.stepRecord(outer), runId)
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
