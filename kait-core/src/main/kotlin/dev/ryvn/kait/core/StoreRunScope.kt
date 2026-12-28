package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.withoutWrites
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * Experimental: runs [block] as run [runId] of this store, without an agent and without a model. Each `durableStep` in it is
 * recorded before it runs and after it ended, so that a later call with the same [runId], in this process or another one,
 * goes on where the last one stopped. For one write whose outcome you want as a value, use [recordedWrite].
 *
 * Take [runId] from the business operation, such as `refund-42`, not from a request: a new id is a new run, whose steps all
 * run again. On a store with run leases ([RunLeases]) the scope runs under the lease of its run, the caller's when it holds
 * one, so one worker at a time is in it; another one gets KAIT-E126 (`StepRunning`) with the end of that lease in
 * `leaseUntil`. A run that was created outside any lease, as `Agent.runScope` does alone, has no lease to take.
 *
 * [timeout] bounds the whole scope and throws [KaitTimeoutException] (KAIT-E103). The run stays open when the scope ended,
 * since it cannot know that no other scope follows: call [finishRun] after the last one, so that the store may prune it.
 * The steps of a finished run stay readable here, and a new one throws KAIT-E126 (`RunFinished`).
 */
@ExperimentalKaitApi
public suspend fun <T> ExecutionStore.runScope(
    runId: String,
    timeout: Duration = 2.minutes,
    block: suspend StoreRunScope.() -> T,
): T {
    require(runId.isNotBlank()) {
        "runScope got a blank runId. Pass the id of the business operation, such as \"refund-42\": a later call with the same " +
            "id goes on where this one stopped."
    }
    requirePositive(timeout, "runScope")
    val open = OpenScope(this, runId, currentCoroutineContext()[OpenScope])
    return underRunLease(runId) { finished ->
        stepsOnly(runId, timeout) { state ->
            state.onlyRead = finished
            withContext(open) { StoreRunScope(state).block() }
        }
    }
}

/** Marks the coroutines of a `runScope` of [store], inside those of [around]. */
@OptIn(ExperimentalKaitApi::class)
internal class OpenScope(val store: ExecutionStore, val runId: String, val around: OpenScope?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OpenScope>
}

/**
 * Experimental: the steps of a run that has no agent, inside `runScope` on an execution store. `durableStep` and `readStep` are
 * those of [dev.ryvn.kait.KaitRunScope], with the same records, keys and errors; there is no model and there are no tools here.
 */
@ExperimentalKaitApi
public class StoreRunScope internal constructor(private val state: DurableRunState) {
    /** The id this scope was opened with. */
    public val runId: String get() = state.runId

    /**
     * Experimental durable step: [block] is entered only when the store has no record of step [id] at [version]. One that
     * fails without saying whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * It is the `durableStep` of [dev.ryvn.kait.KaitRunScope], which has all the rules: a completed step returns its stored
     * result; one left started throws KAIT-E126 until you reconcile it; [boundTo] is the input the work is for, and a record of
     * other input is refused (KAIT-E133); throw `ToolException` in [block] only when nothing took effect; pass [retry] only
     * when repeating [block] does no harm. Send the other system an idempotency key of your own.
     */
    public suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        block: suspend () -> T,
    ): T {
        refuseInReadStep("Durable step '$id'")
        return state.durableStep(StepKey(id, version), boundTo, serializer, retry, block)
    }

    /**
     * Experimental durable step bound to [boundTo], with the serializer for [T] inferred. A [block] that fails without saying
     * whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend () -> T,
    ): T = durableStep(id, version, boundTo, serializer<T>(), retry, block)

    /**
     * Experimental durable step bound to the string [boundTo], with the serializer for [T] inferred. A [block] that fails
     * without saying whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend () -> T,
    ): T = durableStep(id, version, JsonPrimitive(boundTo), serializer<T>(), retry, block)

    /**
     * Experimental read step: runs [block], a lookup or other work without an outside effect, and records only how it ended,
     * so [block] may run again until an end is recorded. It is the `readStep` of [dev.ryvn.kait.KaitRunScope], which has all
     * the rules. A write tool, a `durableStep` or a [recordedWrite] in [block] is refused (KAIT-E146); an effect of your own
     * code is not seen.
     */
    public suspend fun <T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        block: suspend () -> T,
    ): T {
        val key = StepKey(id, version)
        return state.readStep(key, boundTo, serializer, retry) {
            withoutWrites({ tool -> writeInReadStep(runId, key, "Write tool '$tool'") }, block)
        }
    }

    /** Experimental [readStep] bound to [boundTo], with the serializer for [T] inferred. */
    public suspend inline fun <reified T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend () -> T,
    ): T = readStep(id, version, boundTo, serializer<T>(), retry, block)

    /** Experimental [readStep] bound to the string [boundTo], with the serializer for [T] inferred. */
    public suspend inline fun <reified T> readStep(
        id: String,
        version: Int,
        boundTo: String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend () -> T,
    ): T = readStep(id, version, JsonPrimitive(boundTo), serializer<T>(), retry, block)

    /**
     * Experimental: bounds [block] by [timeout] and throws [KaitTimeoutException] (KAIT-E103) when it had not ended. A
     * timeout inside [block] that expires first passes through unchanged.
     */
    public suspend fun <T> withDeadline(timeout: Duration, block: suspend () -> T): T {
        val finished = withTimeoutOrNull(timeout) { Ended(block()) } ?: throw KaitTimeoutException(timeout)
            .withBound("withDeadline", "Its block had not ended. Raise the timeout passed to withDeadline, or shorten the block.")
        return finished.value
    }

    private class Ended<T>(val value: T)
}

internal fun requirePositive(timeout: Duration, function: String) {
    require(timeout.isPositive()) { "$function got the timeout $timeout. Pass how long it may take at most, such as 2.minutes." }
}

/** Runs [block] as a scope over run [runId] that has no agent, bounded by [timeout], under the lease the caller holds. */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <T> ExecutionStore.stepsOnly(runId: String, timeout: Duration, block: suspend (DurableRunState) -> T): T {
    val state = DurableRunState(this, runId, currentCoroutineContext()) { stepsOnlyConfiguration(this) }
    return withRunDeadline(timeout) { withContext(state.leaseCheck()) { state.asScope { block(state) } } }
}

/**
 * Runs [block] under the lease of run [runId]: the one the caller holds, else one taken for [block], also when the run is
 * created in it. A store without leases, a run created outside any lease and a finished run have none to take; [block] then
 * runs without one, told whether the run is finished, and the store refuses what needs one.
 */
@OptIn(ExperimentalKaitApi::class)
internal suspend fun <T> ExecutionStore.underRunLease(runId: String, block: suspend (finished: Boolean) -> T): T {
    if (this !is RunLeases) return block(false)
    var held = false
    return try {
        withRunLease(runId) {
            held = true
            block(false)
        }
    } catch (e: ExecutionConflictException) {
        if (held || (e.reason != ExecutionConflictReason.RunFinished && e.reason != ExecutionConflictReason.StaleVersion)) throw e
        block(e.reason == ExecutionConflictReason.RunFinished)
    }
}

/** What a run without an agent is set up as: no tools, the store that keeps it, and the version of Kait. */
@OptIn(ExperimentalKaitApi::class)
private fun stepsOnlyConfiguration(store: ExecutionStore): AgentConfiguration = AgentConfiguration(
    buildJsonObject {
        put("schemaVersion", 2)
        put("kind", "kait.steps-only")
        put("tools", JsonArray(emptyList()))
        put(
            "stores",
            JsonObject(
                mapOf(
                    "execution" to JsonPrimitive(className(store)),
                    "leases" to JsonPrimitive(store is RunLeases),
                    "records" to JsonPrimitive(store is RunRecords),
                ),
            ),
        )
        put("kaitVersion", KAIT_VERSION)
    },
)
