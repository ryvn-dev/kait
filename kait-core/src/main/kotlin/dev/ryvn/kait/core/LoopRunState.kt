@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.Usage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * A run's token counts in Long, so budgets compare past [Int.MAX_VALUE]; [usage] is the public view, each count
 * saturating at [Int.MAX_VALUE].
 */
internal class TokenTotals(val input: Long = 0, val output: Long = 0) {
    val total: Long get() = input + output

    val usage: Usage get() = Usage(saturated(input), saturated(output))

    operator fun plus(usage: Usage): TokenTotals = TokenTotals(input + usage.inputTokens, output + usage.outputTokens)

    operator fun plus(other: TokenTotals): TokenTotals = TokenTotals(input + other.input, output + other.output)

    /** These totals, raised to [usage] where a hook reported more. */
    fun atLeast(usage: Usage): TokenTotals =
        TokenTotals(maxOf(input, usage.inputTokens.toLong()), maxOf(output, usage.outputTokens.toLong()))

    fun cost(pricing: TokenPricing): Double =
        (input * pricing.inputPerMillionTokens + output * pricing.outputPerMillionTokens) / 1_000_000

    private fun saturated(count: Long): Int = count.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
}

@OptIn(ExperimentalKaitApi::class)
internal class LoopRun(
    runId: String,
    private val modelCalls: RunModelCalls? = null,
    val providerAttempts: AtomicInteger = AtomicInteger(0),
    val tokens: AtomicReference<TokenTotals> = AtomicReference(TokenTotals()),
    /** The record of the stored run this run writes, when its store keeps records; null for any other run. */
    val recorder: RunRecorder? = null,
    /** Counts what a child run spends against the runs above it; null for any other run. */
    val above: ChildTally? = null,
    /** The run whose counts these are: this one, or for a child scope the run it was opened in. */
    val countedRunId: String = runId,
    /** The names the manifest gives the limits of this run's middleware, by the counter each counts in. */
    val limitNames: Map<String, String> = emptyMap(),
    /** Reads the whole text of the cut output that a step of this run keeps; null for a run whose store holds no steps of it. */
    val keptOutput: (suspend (StepKey) -> String?)? = null,
    /** The token limits over every run that this run's model calls count toward, those of the runs above it first. */
    val storedBudgets: List<StoredBudget> = emptyList(),
    /** The files this run's limits count: those sent with its message, those its tools handed over here and those a resumed turn already named. */
    val files: RunFiles = RunFiles(),
    /** Remembers what the stores of a turn threw, for the model calls that read files; null for a run that is no turn. */
    val storeFailures: StoreFailures? = null,
) : KaitRun(runId) {
    /** How each of the model's calls ended, and the child runs they handed work to. */
    val calls: RunCalls = RunCalls()

    /** How often each call, by operation id, was counted in the counter of a tool call limit. */
    val passes: MutableMap<Pair<String, String>, Int> = ConcurrentHashMap()

    /** The files of messages that a model call of this run found gone, so each is logged once. */
    val goneFiles: MutableSet<FileContentPart> = ConcurrentHashMap.newKeySet()

    /** The calls, by operation id, that a resumed turn counted before their middleware runs again. */
    val alreadyCounted: MutableSet<Pair<String, String>> = ConcurrentHashMap.newKeySet()

    /** What this run spent so far, its own child runs included. */
    val spent: ChildCharge
        get() = tokens.get().let { ChildCharge(providerAttempts.get(), it.input, it.output) }

    @ExperimentalKaitApi
    override suspend fun callModel(request: ModelRequest): ModelResponse =
        (modelCalls ?: throw RunModelCalls.outsideRun(runId)).call(request, runId)

    override fun providerAttemptCount(): Int = providerAttempts.get()
}

internal class RunModelCalls(
    private val metered: suspend (ModelRequest) -> Pair<ModelResponse, Usage>,
) {
    private val pending = AtomicReference(TokenTotals())

    @Volatile
    private var open = true

    suspend fun call(request: ModelRequest, runId: String): ModelResponse {
        if (!open) throw outsideRun(runId)
        val (response, usage) = metered(request)
        pending.updateAndGet { it + usage }
        return response
    }

    fun drain(): TokenTotals = pending.getAndSet(TokenTotals())

    fun close() {
        open = false
    }

    companion object {
        fun outsideRun(runId: String): KaitConfigurationException = KaitConfigurationException(
            "KAIT-E125",
            "KaitRun.callModel was called outside run '$runId', after the run ended, so " +
                "its usage, budget, and provider attempts could not be counted and the " +
                "model was not called. Call it while the run is active: from a hook, " +
                "wrapModelCall, wrapToolCall, or a tool, not from a coroutine that " +
                "outlives the run.",
        )
    }
}
