@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/** Runs a scope's block between the agent's beforeAgent and afterAgent hooks; a child scope runs its own. */
@OptIn(ExperimentalKaitApi::class)
internal interface ScopeHooks {
    suspend fun <T> run(block: suspend () -> T): T
}

internal class LoopRunScope<C>(
    override val runId: String,
    override val model: ModelPort,
    override val tools: ToolPort,
    private val usageOf: () -> Usage,
    private val modelCalls: RunModelCalls,
    private val durable: DurableRunState?,
    private val approvalCalls: ApprovalCalls,
    private val hooks: ScopeHooks,
    private val turnSteps: TurnSteps<C>,
) : KaitRunScope<C>() {
    override val usage: Usage get() = usageOf()

    @ExperimentalKaitApi
    override suspend fun <T> childScope(block: suspend KaitRunScope<C>.() -> T): T {
        val child = LoopRunScope<C>(
            java.util.UUID.randomUUID().toString(), model, tools, usageOf, modelCalls, durable, approvalCalls, hooks, turnSteps,
        )
        val parent = currentCoroutineContext()[KaitRun] as? LoopRun
        return withContext(
            LoopRun(
                child.runId, modelCalls, parent?.providerAttempts ?: AtomicInteger(0),
                parent?.tokens ?: AtomicReference(TokenTotals()), parent?.recorder, parent?.above,
                parent?.countedRunId ?: child.runId, parent?.limitNames.orEmpty(),
                storedBudgets = parent?.storedBudgets.orEmpty(),
            ),
        ) { hooks.run { child.block() } }
    }

    @ExperimentalKaitApi
    override suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer, ToolRetryPolicy.Never, block)

    @ExperimentalKaitApi
    override suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        refuseInReadStep("Durable step '$id'")
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "durableStep '$id' needs an execution store, but this run scope has none, so nothing " +
                "would be recorded. Open the scope with runScope(executionStore, runId, context) " +
                "using a stable run id.",
        )
        return state.durableStep(StepKey(id, version), boundTo, serializer, retry) { block() }
    }

    @ExperimentalKaitApi
    override suspend fun <T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "readStep '$id' needs an execution store, but this run scope has none, so its result would be recorded " +
                "nowhere and the block did not run. Open the scope with runScope(executionStore, runId, context) using a " +
                "stable run id.",
        )
        val key = StepKey(id, version)
        return state.readStep(key, boundTo, serializer, retry) {
            refusingWrites({ tool -> writeInReadStep(state.runId, key, "Write tool '$tool'") }) { block() }
        }
    }

    @ExperimentalKaitApi
    override suspend fun turnStep(id: String, version: Int, message: String, owner: TurnOwner): Turn =
        turnSteps.run(durable, StepKey(id, version), null, message, owner)

    @ExperimentalKaitApi
    override suspend fun turnStep(id: String, version: Int, agent: Agent<C>, message: String, owner: TurnOwner): Turn =
        turnSteps.run(durable, StepKey(id, version), agent, message, owner)

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
    ): ApprovalCall = callAfterApproval(
        id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers = null, lease = null,
    )

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
        approvers: (suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean)?,
        lease: Duration?,
    ): ApprovalCall {
        refuseInReadStep("callAfterApproval '$id'")
        return approvalCalls.call(
            durable, id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers, lease,
        )
    }
}

/**
 * The `boundTo` durableStep records in a step's intent, `{"step":<id>,"version":<version>,"boundTo":<this>}`:
 * [canonicalArgumentsHash] of `{"boundTo":<boundTo>}`.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun boundToHash(boundTo: JsonElement): String = canonicalArgumentsHash(buildJsonObject { put("boundTo", boundTo) })

/** The intent durableStep records when it starts step [id] at [version] bound to the [boundToHash] [bound]. */
internal fun durableStepIntent(id: String, version: Int, bound: String): JsonObject =
    buildJsonObject { put("step", id); put("version", version); put("boundTo", bound) }

/**
 * [e], thrown by a durable step's block, when it says that nothing took effect, by the rule a write tool's handler
 * follows: a [ToolException], a denial or a configuration error. Null for any other failure, which leaves that open.
 */
private fun definiteFailure(e: Throwable): KaitException? =
    if (e is ToolException || e is ToolDeniedException || e is KaitConfigurationException) e else null

/**
 * Whether a durable step's block that failed with [error] may run again under its retry policy: the failure leaves the
 * effect open and another attempt could end otherwise, no write in the block ended unknown, and none completed under a
 * key the next attempt would not send again.
 */
private fun mayRepeat(error: Throwable, element: DurableStepElement): Boolean =
    definiteFailure(error) == null &&
        !(error is KaitException && error.outcome == RunOutcome.UnknownOutcome) &&
        ((error as? CutOffException)?.cause ?: error).let { it !is CancellationException || it is TimeoutCancellationException } &&
        attemptRetryable(error) &&
        element.watch.unknownWrite == null && !element.watch.newKeyWrite

/**
 * KAIT-E123 for a step whose block threw [cause], which leaves its effect open, or threw it after [landedWrite]
 * completed or after an earlier attempt that left it open ([afterOpenAttempt]).
 */
private fun unknownStepOutcome(
    runId: String,
    step: StepKey,
    cause: Throwable,
    landedWrite: String?,
    afterOpenAttempt: Boolean,
): UnknownToolOutcomeException =
    UnknownToolOutcomeException(
        step.id, stepIntentId(runId, step),
        "Durable step '${step.id}' version ${step.version} of run '$runId' failed with " +
            "${cause::class.qualifiedName ?: "a Throwable"} " +
            when {
                landedWrite != null -> "after its write tool '$landedWrite' completed"
                afterOpenAttempt -> "after an earlier attempt that did not say whether its effect happened"
                else -> "which does not say whether its effect happened"
            } +
            ", so its outcome is unknown. The step stays started, and calling it again throws KAIT-E126 until it is " +
            "reconciled. Ask the other system by your idempotency key, then record what it says with " +
            "reconcileCompleted or reconcileFailed. Do not repeat the work under a new step id or version, unless the " +
            "step has no outside effect. A block that knows nothing took effect throws ToolException, which records " +
            "the step as failed.",
        cause,
    )

/** The identity a step whose outcome is unknown is reported under, as an approved call of that step would be. */
private fun stepIntentId(runId: String, step: StepKey): String = OperationId.ApprovalCall(runId, step).encoded

private fun unknownWriteInStep(runId: String, step: StepKey, unknown: UnknownEffect): UnknownToolOutcomeException =
    UnknownToolOutcomeException(
        unknown.name, unknown.intentId,
        "${unknown.what} '${unknown.name}' outcome is unknown for intent '${unknown.intentId}', in durable step " +
            "'${step.id}' version ${step.version} of run '$runId'. The block ended, but the step was not recorded: it " +
            "stays started, and calling it again throws KAIT-E126 until it is reconciled. Ask the other system by " +
            "intent '${unknown.intentId}', then record what it says with reconcileCompleted or reconcileFailed. Do " +
            "not retry under a new identity.",
    )

@OptIn(ExperimentalKaitApi::class)
private fun boundToConflict(runId: String, record: StepRecord, recorded: String?, requested: String): KaitConfigurationException {
    val step = record.step
    val open = record is StepRecord.Started
    return KaitConfigurationException(
        "KAIT-E133",
        "Durable step '${step.id}' version ${step.version} of run '$runId' is recorded for other input " +
            "(recorded boundTo ${recorded ?: "missing"}, this call $requested), so the block did not run and no " +
            "recorded result was returned. " +
            (if (open) {
                "That step was started and its outcome is not recorded, so its call may already have happened. First ask " +
                    "the other system by your idempotency key and record what it says with reconcileCompleted or " +
                    "reconcileFailed: until then, the same work under another step id, version or run id can repeat it. "
            } else {
                ""
            }) +
            "A step id and version are one piece of work on one input: for new input use a new step id or version, or a " +
            "new run id${if (open) ", once the open step is reconciled" else ""}. A record without boundTo was written " +
            "by hand or by an earlier alpha, which this alpha does not migrate.",
    )
}

@OptIn(ExperimentalKaitApi::class)
private fun <T> recordedResult(runId: String, step: StepKey, payload: JsonElement, serializer: KSerializer<T>): T {
    val result = (payload as? JsonObject)
        ?.takeIf { (it["v"] as? JsonPrimitive)?.let { v -> !v.isString && v.intOrNull == 1 } == true }
        ?.get("result")
        ?: throw undecodableResult(runId, step, serializer, "it is not in that shape", null)
    return try {
        Json.decodeFromJsonElement(serializer, result)
    } catch (e: Exception) {
        throw undecodableResult(runId, step, serializer, "its result does not decode with the step's serializer", e)
    }
}

@OptIn(ExperimentalKaitApi::class)
private fun undecodableResult(
    runId: String,
    step: StepKey,
    serializer: KSerializer<*>,
    problem: String,
    cause: Throwable?,
): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E132",
    "Durable step '${step.id}' version ${step.version} of run '$runId' has a recorded result that cannot be read as " +
        "${serializer.descriptor.serialName}, so it was not returned and the step was not run again. durableStep " +
        "records {\"v\":1,\"result\":<value>}, the value encoded by the step's serializer, and $problem. Record a " +
        "reconciled result in that shape. A recorded result is final: correct it in the store itself.",
    cause,
)

@OptIn(ExperimentalKaitApi::class)
private fun unencodableResult(
    runId: String,
    step: StepKey,
    serializer: KSerializer<*>,
    cause: Throwable,
): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E132",
    "Durable step '${step.id}' version ${step.version} of run '$runId' returned a value that " +
        "${serializer.descriptor.serialName} cannot encode, so no result was recorded. The block ran and its effect " +
        "may have happened, so the step stays started and is not run again (KAIT-E126 on the next call). Make the " +
        "step return a value its serializer encodes, such as a finite number; then check the other system and record " +
        "what you find with reconcileCompleted or reconcileFailed.",
    cause,
)

/** What a durable step records of its block's [definiteFailure] [e]. */
private fun failurePayload(e: KaitException): JsonObject =
    durableFailurePayload(e::class.qualifiedName ?: "Throwable", e.code, e.message)

/** The recorded message, or for a failure recorded without one its type, or else the whole record. */
internal fun recordedMessage(error: JsonElement): String {
    val fields = error as? JsonObject
    val type = (fields?.get("type") as? JsonPrimitive)?.contentOrNull
    return (fields?.get("message") as? JsonPrimitive)?.contentOrNull
        ?: type?.let { "$it (its message is not recorded)." }
        ?: (error as? JsonPrimitive)?.contentOrNull
        ?: error.toString()
}

/**
 * Marks the coroutines of durable step [step] of the run scope that holds [state], inside the block or handler
 * [enclosing] watches when there is one; [watch] sees the writes made in them.
 */
internal class DurableStepElement(
    val state: DurableRunState,
    val step: StepKey,
    private val enclosing: EffectWatch?,
) : AbstractCoroutineContextElement(Key) {
    val watch: EffectWatch = EffectWatch(state.runId, enclosing)

    /** Set once the step's end is recorded. A step that stops without it stays started, however it stopped. */
    @Volatile
    var recorded: Boolean = false

    /** Notes around this step that it stays started, so a block that catches its failure cannot complete. */
    fun noteLeftStarted() {
        enclosing?.noteUnknown(UnknownEffect("Durable step", step.id, stepIntentId(state.runId, step)))
    }

    companion object Key : CoroutineContext.Key<DurableStepElement>
}

/**
 * The run scope's model port: [call] sends one request; given a chunk sink it streams, sending text as it arrives
 * and then one last chunk with the call's tool calls, usage, finish reason and refusal. A failure is thrown to the
 * collector after every chunk sent before it, so text streamed before a dropped connection is not lost.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun managedModelPort(
    coroutines: ScopeCoroutines,
    call: suspend (ModelPortRequest, (suspend (ModelChunk) -> Unit)?) -> ModelResponse,
): ModelPort =
    object : ModelPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override suspend fun complete(request: ModelPortRequest): ModelResponse {
            coroutines.check("model port", "the model was not called")
            return call(request, null)
        }

        override fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
            coroutines.check("model port", "the model was not called")
            coroutineScope {
                val chunks = Channel<ModelChunk>(Channel.BUFFERED)
                val failure = AtomicReference<Throwable?>()
                val producer = launch {
                    try {
                        call(request) { chunk -> chunks.send(chunk) }
                    } catch (e: Throwable) {
                        failure.set(e)
                    } finally {
                        chunks.close()
                    }
                }
                try {
                    for (chunk in chunks) emit(chunk)
                } catch (e: Throwable) {
                    producer.cancel()
                    throw e
                }
                producer.join()
                failure.get()?.let { throw it }
            }
        }
    }

/** The last chunk of a streamed port call: everything the call returned except the text already streamed. */
internal fun finalChunk(response: ModelResponse): ModelChunk =
    ModelChunk(toolCalls = response.message.toolCalls, usage = response.usage, finishReason = response.finishReason)
        .withRefusalDelta(response.refusal)

@OptIn(ExperimentalKaitApi::class)
internal fun managedToolPort(
    specs: List<ToolSpec>,
    coroutines: ScopeCoroutines,
    callTool: suspend (ToolCall, Int, Int) -> ToolResult,
): ToolPort =
    object : ToolPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override val tools: List<ToolSpec> = specs
        override suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult {
            require(step >= 0 && index >= 0) { "step and index must not be negative; got step $step, index $index." }
            coroutines.check("tool port", "the tool did not run")
            return callTool(call, step, index)
        }
    }

/** The coroutines of one run scope; its managed ports run only inside them, where the deadline and limits apply. */
internal class ScopeCoroutines(private val runId: String) {
    @Volatile
    private var root: Job? = null

    @Volatile
    private var closed = false

    fun open(job: Job) {
        root = job
    }

    fun close() {
        closed = true
    }

    suspend fun check(port: String, notDone: String) {
        val scope = root
        val caller = currentCoroutineContext()[Job]
        if (!closed && scope != null && caller != null && (caller === scope || scope.isAncestorOf(caller))) return
        throw KaitConfigurationException(
            "KAIT-E125",
            "The $port of run scope '$runId' was called after the scope returned or from a coroutine outside it " +
                "(another CoroutineScope, GlobalScope, runBlocking or NonCancellable), where the run's deadline, " +
                "budget and provider attempt limit cannot bound it, so $notDone. Call the port from the runScope " +
                "block or from coroutines it starts, such as coroutineScope { async { } }, before the block returns.",
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun Job.isAncestorOf(job: Job): Boolean = generateSequence(job.parent) { it.parent }.any { it === this }
}

@OptIn(ExperimentalKaitApi::class)
internal class DurableRunState(
    store: ExecutionStore,
    val runId: String,
    leaseContext: CoroutineContext = EmptyCoroutineContext,
    configuration: (() -> AgentConfiguration)? = null,
) {
    /** What the stores of this run threw; [store] and [recorder] note theirs. */
    val storeFailures: StoreFailures = StoreFailures()

    /**
     * The store, whose calls run under [leaseContext] when it has run leases: the context the scope was opened in,
     * holding the lease it was opened under, so a scope kept past that lease never uses a later one.
     */
    val store: ExecutionStore =
        if (store is RunLeases) {
            LeasedStoreCalls(store, storeFailures, leaseContext.minusKey(Job).minusKey(ContinuationInterceptor))
        } else {
            StoreCalls(store, storeFailures)
        }

    val mutex: Mutex = Mutex()

    @Volatile
    var version: Long = RunSnapshot.NO_VERSION

    private val stops: RunStops? = store as? RunStops

    /** The run this child run works for, until [stopAsked] read what that one was asked; null for any other run. */
    @Volatile
    var stopsWith: String? = null

    /** The request to stop that this run came to, by [stopAsked] or a refused start: from then on nothing starts here. */
    @Volatile
    var stopping: StopRequest? = null
        private set

    /** The run as it was last loaded, when it was at rest then: a request to stop is taken for seen until it is saved Running. */
    @Volatile
    private var resting: RunSnapshot? = null

    /**
     * The run's record, when its store keeps records: events are recorded once the run exists, under the lease the
     * scope was opened under, like the store calls.
     */
    val recorder: RunRecorder? = (store as? RunRecords)?.let { records ->
        RunRecorder(records, runId, if (store is RunLeases) leaseContext else EmptyCoroutineContext, storeFailures, configuration) {
            version != RunSnapshot.NO_VERSION
        }
    }

    private val underlying: ExecutionStore = store

    /**
     * Checks that this scope may go on with the run: its coroutine is active and, for a store with run leases, the
     * lease the scope was opened under is live, or the run was created outside any lease.
     */
    suspend fun checkLease() {
        currentCoroutineContext().ensureActive()
        (store as? RunLeases)?.checkRunLease(runId)
    }

    /**
     * Why the scope may not record a step's outcome now: the store's refusal of the lease check, or the failure that
     * kept the check from running; null when the scope may go on. A cancellation is thrown, not returned.
     */
    suspend fun leaseFailure(): Exception? =
        try {
            (store as? RunLeases)?.checkRunLease(runId)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }

    /** Whether [step] is stored as started though recording its start ended in [failure]; true when the store cannot say. */
    suspend fun leftStarted(step: StepKey, failure: Throwable): Boolean {
        if (!startMayStand(failure)) return false
        return try {
            withContext(NonCancellable) { withTimeoutOrNull(QUIET_BOUND) { store.loadRun(runId) } }.let { it == null || it.wasStarted(step) }
        } catch (unread: Throwable) {
            if (isFatal(unread)) throw unread
            true
        }
    }

    /**
     * Records the start of [step] with [intent]; the caller holds [mutex]. A read step whose block runs in this process
     * has no record yet, so nothing starts under its id: its result would end that other work. A caller that [entered]
     * the step itself is the one that runs it.
     */
    suspend fun startStep(step: StepKey, intent: JsonElement, entered: Boolean = false) {
        if (!entered && inFlight(step)) throw stepConflict(runId, ExecutionConflictReason.StepRunning, step, startedHere = false, leaseUntil = null)
        if (stopping != null) throw stopRefusal(step)
        wake()
        version = try {
            store.startStep(runId, step, intent, version)
        } catch (e: ExecutionConflictException) {
            if (e.reason == ExecutionConflictReason.StopRequested) stopAsked()
            throw e
        }
        startedSteps += step
    }

    /**
     * The request to stop that this run has to come to, null while there is none: one query, and none any more once it
     * found one. A child run asks first what the run it works for was asked, and stores that request for itself: it may have
     * been created after whoever asked looked for it.
     */
    suspend fun stopAsked(): StopRequest? {
        stopping?.let { return it }
        val stops = stops ?: return null
        val above = stopsWith.also { stopsWith = null }
        val asked = storeFailures.noting {
            stops.stopRequest(runId)?.takeIf { it.open } ?: above?.let { stops.stopRequest(it) }?.takeIf { it.open }
                ?.let { stops.requestStop(runId, it.by, it.reason, it.resumable) }
        }
        return asked?.also { stopping = it }
    }

    /** The request that finished this run where it waited; null when none did. */
    suspend fun finishedByStop(): StopRequest? =
        stops?.let { stops -> storeFailures.noting { stops.stopRequest(runId) } }?.takeIf { it.seen && !it.resumable }

    /** What a start, a read or a model call that would begin is refused with once the run was asked to stop. */
    fun stopRefusal(step: StepKey? = null): ExecutionConflictException =
        ExecutionConflictException(runId, ExecutionConflictReason.StopRequested, step = step)

    /** Throws [stopRefusal] when the run was asked to stop ([stopAsked]): what comes next has no start that the store refuses. */
    suspend fun requireNoStop(step: StepKey? = null) {
        if (stopAsked() != null) throw stopRefusal(step)
    }

    /**
     * True when a step or read of a scope found the run at rest and saved it Running, and no approval moved it since, or when
     * a turn step of this scope came to rest, so that the run is one that waits.
     */
    @Volatile
    var woken: Boolean = false

    /**
     * Saves [run], when it was at rest, as Running before it goes on, its state as it was: a request to stop stored from
     * then on finds it at work. The caller holds [mutex].
     */
    suspend fun working(run: RunSnapshot?) {
        if (run?.status != RunStatus.Waiting) return
        version = store.saveRun(runId, RunStatus.Running, run.state, version)
        woken = true
    }

    /** [working] for work that starts no step here, as the turn of a step that was started before; the caller holds [mutex]. */
    suspend fun wake() = working(resting?.takeIf { it.version == version })

    /** True when [other] is the store this run is in, the same instance. */
    fun isIn(other: ExecutionStore?): Boolean = other === underlying

    /** The request to stop run [run] that is in force or was the last one; null when there is none or the store takes none. */
    suspend fun stopRequestOf(run: String): StopRequest? = stops?.let { stops -> storeFailures.noting { stops.stopRequest(run) } }

    /**
     * Runs [block], the body of a run scope over this run. Once it ended, the run comes to rest where it has to
     * ([restAfterScope]) and its record says how the scope ended.
     */
    suspend fun <T> asScope(block: suspend () -> T): T {
        val returned = try {
            block().also { restAfterScope() }
        } catch (e: Throwable) {
            if (e !is CancellationException && !isFatal(e)) {
                try {
                    restAfterScope()
                } catch (unsaved: Exception) {
                    if (unsaved !== e) e.addSuppressed(unsaved)
                }
            }
            recorder?.exit(version, e)
            throw e
        }
        recorder?.exit(version, null)
        return returned
    }

    /**
     * Brings the run to rest at the end of a scope, its state as it is: when it came to a request to stop from which it can
     * go on, when the scope found it at rest and only made steps in it, and when a turn step of it waits or was stopped.
     */
    private suspend fun restAfterScope() {
        val asked = stopping?.resumable == true
        if (!asked && !woken) return
        try {
            mutex.withLock {
                val stored = loadOrCreate().run
                if (stored.status == RunStatus.Running) version = store.saveRun(runId, RunStatus.Waiting, stored.state, version)
            }
        } catch (e: Exception) {
            // What the block returned stands: a run left Running is continued as one at rest is.
            if (asked || e is CancellationException) throw e
        }
    }

    /**
     * Throws KAIT-E249, before anything that counts toward [total] is started, for a store that keeps no totals: it would
     * take the start and hold nothing. The store is asked once.
     */
    suspend fun requireTotals(total: String) {
        if (keepsTotals) return
        store.limitTotal(total)
        keepsTotals = true
    }

    @Volatile
    private var keepsTotals = false

    /** Whether this scope started [step] itself, so its call may still be in flight. */
    fun startedHere(step: StepKey): Boolean = step in startedSteps

    private val startedSteps = java.util.concurrent.ConcurrentHashMap.newKeySet<StepKey>()

    /** Records [step] as completed with [result], by [recordOutcome]; the caller holds [mutex]. */
    suspend fun completeStep(step: StepKey, result: JsonElement) {
        version = recordOutcome(runId, step, "completed") { store.completeStep(runId, step, result, version) }
    }

    /** Records [step] as failed with [error], by [recordOutcome]; the caller holds [mutex]. */
    suspend fun failStep(step: StepKey, error: JsonElement) {
        version = recordOutcome(runId, step, "failed") { store.failStep(runId, step, error, version) }
    }

    /** Records the end [payload] of [step], a read, which has no start, by [recordReadEnd]; the caller holds [mutex]. */
    suspend fun recordRead(step: StepKey, payload: JsonElement, completed: Boolean) {
        version = recordReadEnd(runId, step) {
            if (completed) store.completeStep(runId, step, payload, version) else store.failStep(runId, step, payload, version)
        }
    }

    /**
     * Whether the store holds [payload] as the end of read step [step] though the call that recorded it failed; false when
     * the store cannot say. The caller holds [mutex].
     */
    suspend fun tookRead(step: StepKey, payload: JsonElement): Boolean {
        val record = try {
            withTimeoutOrNull(QUIET_BOUND) { store.loadRun(runId) }?.readRecord(step)
        } catch (unread: Exception) {
            if (unread is CancellationException && !cancelledInside(unread)) throw unread
            null
        }
        if (record == null || record.end != payload) return false
        version = record.runVersion
        return true
    }

    /** Whether step [key] of this run, in this store, is running in a block of this process now. */
    fun inFlight(key: StepKey): Boolean = running.containsKey(RunningStep(underlying, runId, key))

    /** Marks [key] as running here when no block of this process runs it; false, and nothing changed, when one does. */
    fun enterIfFree(key: StepKey): Boolean = running.putIfAbsent(RunningStep(underlying, runId, key), 1) == null

    fun enter(key: StepKey) {
        running.merge(RunningStep(underlying, runId, key), 1, Int::plus)
    }

    fun leave(key: StepKey) {
        running.computeIfPresent(RunningStep(underlying, runId, key)) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    /** The lease check of the run scope's tool calls, for a store with run leases; empty otherwise. */
    fun leaseCheck(): CoroutineContext = if (store is RunLeases) RunLeaseCheck(this) else EmptyCoroutineContext

    private class RunningStep(val store: ExecutionStore, val runId: String, val step: StepKey) {
        override fun equals(other: Any?): Boolean =
            other is RunningStep && other.store === store && other.runId == runId && other.step == step

        override fun hashCode(): Int = (System.identityHashCode(store) * 31 + runId.hashCode()) * 31 + step.hashCode()
    }

    private companion object {
        /** Steps whose block runs in this process, by store identity, run and step; a count per nested entry. */
        val running = java.util.concurrent.ConcurrentHashMap<RunningStep, Int>()
    }

    /** Names this scope as the owner of the approval steps it starts. */
    val owner: String = java.util.UUID.randomUUID().toString()

    /**
     * Loads the run, creating it when it was never saved; the first load fixes the version this scope writes against.
     * A run this scope holds a version of and the store no longer has (finished and evicted, or deleted) is
     * `RunNotFound`, never created again: a new run under its id has none of its step records, so a write that already
     * ran would run again.
     */
    suspend fun loadOrCreate(): StoredRun {
        val stored = store.loadRun(runId)
        if (stored == null) {
            if (version != RunSnapshot.NO_VERSION) {
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.RunNotFound, expectedVersion = version, actualVersion = RunSnapshot.NO_VERSION,
                )
            }
            val state = JsonObject(emptyMap())
            version = store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            return StoredRun(RunSnapshot(runId, RunStatus.Running, state, version), emptyList(), emptyList())
        }
        if (version == RunSnapshot.NO_VERSION) version = stored.run.version
        resting = stored.run.takeIf { it.status == RunStatus.Waiting }
        return stored
    }

    /**
     * Runs [block] as durable step [key] on the input [boundTo], or gives back what the step ended with before: its start is
     * recorded before the block and its end after it.
     */
    suspend fun <T> durableStep(
        key: StepKey,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend () -> T,
    ): T {
        val bound = boundToHash(boundTo)
        val element = DurableStepElement(this, key, currentCoroutineContext()[EffectWatch])
        mutex.withLock {
            val stored = loadOrCreate()
            val record = stored.durableRecord(key)
            if (record != null) {
                val recorded = ((record.intent as? JsonObject)?.get("boundTo") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if (recorded != bound) throw boundToConflict(runId, record, recorded, bound)
            }
            when (record) {
                is StepRecord.Completed -> {
                    checkLease()
                    return recordedResult(runId, key, record.result, serializer)
                }
                is StepRecord.Failed -> throw DurableStepFailedException(runId, key, recordedMessage(record.error))
                is StepRecord.Started -> {
                    element.noteLeftStarted()
                    throw ExecutionConflictException(
                        runId,
                        if (inFlight(key)) ExecutionConflictReason.StepRunning else ExecutionConflictReason.StepOutcomeUnknown,
                        expectedVersion = version, actualVersion = stored.run.version, step = key, approvalId = null,
                        startedHere = startedHere(key), leaseUntil = leaseEnd(record),
                    )
                }
                null -> Unit
            }
            recorder?.useConfiguration()
            try {
                startStep(key, durableStepIntent(key.id, key.version, bound))
            } catch (e: Throwable) {
                if (leftStarted(key, e)) element.noteLeftStarted()
                throw e
            }
            enter(key)
        }
        try {
            checkLease()
            return runStarted(key, element, serializer, retry, block)
        } finally {
            leave(key)
            if (!element.recorded) element.noteLeftStarted()
        }
    }

    /** Runs [block] as read step [key] on the input [boundTo], or gives back its recorded end; [ReadStepCall] says how. */
    suspend fun <T> readStep(
        key: StepKey,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend () -> T,
    ): T = ReadStepCall(this, key, boundToHash(boundTo), serializer).run(retry) { withContext(ReadStepElement(this, key)) { block() } }

    /** Runs the block of step [key], which this call just started, and records what it ended with when that is known. */
    private suspend fun <T> runStarted(
        key: StepKey,
        element: DurableStepElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend () -> T,
    ): T {
        val result = attemptBlock(key, element, retry, block)
        element.watch.unknownWrite?.let { throw unknownWriteInStep(runId, key, it) }
        val encoded = try {
            encodedResult(serializer, result)
        } catch (e: Exception) {
            throw unencodableResult(runId, key, serializer, e)
        }
        recordKnownEnd { mutex.withLock { completeStep(key, durableResultPayload(encoded)) } }
        element.recorded = true
        return result
    }

    /** Runs the block of step [key] until an attempt returns, or until [retry] or the failure ends it as [blockFailed] says. */
    private suspend fun <T> attemptBlock(
        key: StepKey,
        element: DurableStepElement,
        retry: ToolRetryPolicy,
        block: suspend () -> T,
    ): T {
        val policy = retry as? ToolRetryPolicy.Transient
        val attempts = ToolAttempts(policy?.maxAttempts ?: 1)
        val earlier = mutableListOf<Throwable>()
        while (true) {
            val attempt = attempts.enter()
            val failure = try {
                return withContext(element + element.watch) { block() }
            } catch (e: Throwable) {
                if (isFatal(e) || (e is CancellationException && !currentCoroutineContext().isActive)) throw e
                e
            }
            val repeatable = policy != null && mayRepeat(failure, element)
            val wait = policy?.takeIf { repeatable && attempts.remaining() }?.let { toolRetryDelay(it.initialBackoff, attempt) }
            if (wait == null || outlivesRun(wait)) {
                if (repeatable) logStepRetriesExhausted(runId, key, failure, attempt)
                blockFailed(key, element, failure.after(earlier), afterOpenAttempt = earlier.isNotEmpty())
            }
            logStepRetry(runId, key, failure, attempt, wait)
            earlier += failure
            delay(wait)
            leaseFailure()?.let { lost ->
                throw unknownStepOutcome(runId, key, lost.after(earlier), element.watch.landedWrite, afterOpenAttempt = true)
            }
        }
    }

    /**
     * Throws what the caller of step [key] gets for its block's last [failure]. The step is recorded failed only when the
     * failure says nothing took effect and nothing else says it may have: no write in the block completed or ended
     * unknown, and no earlier attempt failed without saying so ([afterOpenAttempt]). Otherwise it stays started.
     */
    private suspend fun blockFailed(
        key: StepKey,
        element: DurableStepElement,
        failure: Throwable,
        afterOpenAttempt: Boolean,
    ): Nothing {
        if (failure is KaitException && failure.outcome == RunOutcome.UnknownOutcome) throw failure
        recorder?.stepThrew(key, failure)
        element.watch.unknownWrite?.let { throw unknownWriteInStep(runId, key, it).apply { addSuppressed(failure) } }
        val definite = definiteFailure(failure)
        if (definite == null || element.watch.landedWrite != null || afterOpenAttempt) {
            throw unknownStepOutcome(runId, key, failure, element.watch.landedWrite, afterOpenAttempt && definite != null)
        }
        val lost = try {
            leaseFailure()
        } catch (cancelled: CancellationException) {
            cancelled.addSuppressed(failure)
            throw cancelled
        }
        if (lost != null) {
            failure.addSuppressed(lost)
            throw failure
        }
        try {
            recordKnownEnd { mutex.withLock { failStep(key, failurePayload(definite)) } }
            element.recorded = true
        } catch (storeFailure: Throwable) {
            failure.addSuppressed(storeFailure)
        }
        throw failure
    }
}

/** Remembers which call each operation id of one run scope named, so one id never covers two different calls. */
internal class OperationIds {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    fun claim(operationId: String, call: ToolCall) {
        val fingerprint = call.name to canonicalArgumentsHash(call.arguments)
        val previous = calls.putIfAbsent(operationId, fingerprint) ?: return
        if (previous != fingerprint) {
            throw KaitConfigurationException(
                "KAIT-E215",
                "Operation id '$operationId' was already used in this run scope for a different call " +
                    "(tool '${previous.first}'), so tool '${call.name}' was not executed: the id is a write's " +
                    "idempotency key, and reusing it would make the second write look like a retry of the " +
                    "first. Give each tool call its own step and index; repeat a step and index only to " +
                    "repeat the same call.",
            )
        }
    }
}
