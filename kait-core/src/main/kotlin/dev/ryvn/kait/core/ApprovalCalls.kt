@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitClaim
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.time.toKotlinDuration

/**
 * What an approval call decided after the gate: [event] moves the call, and a [result] ends it without running the
 * tool. [atHandler] runs where the handler is called, after every middleware, records that the call is executing and
 * returns the lease the handler runs under, or null when the start was refused. [atEnd] records the end of a
 * call whose handler completed, or said nothing took effect.
 */
internal class ApprovalStep(
    val event: OperationEvent?,
    val result: ToolResult?,
    val atHandler: (suspend (StepStart) -> LeaseDeadline?)? = null,
    val atEnd: (suspend (ToolEnd) -> Unit)? = null,
    val held: HeldApproval? = null,
    val notice: String? = null,
)

/**
 * Whether a call's step may be recorded as started though its handler was never entered: the store took the start, or was
 * asked to record it and what came back was no refusal that says it recorded none. The start holds the [claims], what the
 * call counts toward its tool's limits.
 */
internal class StepStart(val call: String? = null, val claims: List<LimitClaim> = emptyList()) {
    private var asked = false
    private var taken = false

    /** Why the call was not started, once its step says so; null for a call that was not refused here. */
    var refusal: StartRefusal? = null
        private set

    /** Marks that the store is asked next to record the start. */
    fun sent() {
        asked = true
    }

    /** Marks that the store recorded the start, which nothing that fails later takes back. */
    fun taken() {
        taken = true
    }

    /** Marks that the store refused the start for a limit, so that none is recorded whatever fails next. */
    fun notTaken() {
        asked = false
    }

    /** Marks that the call's step says that it was refused, with [refusal]. */
    fun refused(refusal: StartRefusal) {
        this.refusal = refusal
    }

    /** True when the start may be recorded though the call ended in [failure] before its handler. */
    fun mayStand(failure: Throwable): Boolean = taken || (asked && startMayStand(failure))
}

/**
 * A write that was refused where its handler would have been called: the model reads [text], and the application [denial]. It
 * went [overLimit], or an earlier request for it is not settled.
 */
internal class StartRefusal(val text: String, val denial: ToolDeniedException, val overLimit: Boolean)

/** True when a step's start may be recorded though recording it ended in [failure], which is no refusal of the store's. */
internal fun startMayStand(failure: Throwable): Boolean =
    !(failure is ExecutionConflictException && failure.reason != ExecutionConflictReason.StepOutcomeUnknown)

/**
 * The lease of a call this process started: it ends at [until] on the execution store's time, [left] after the store's
 * time read once the start was recorded, and at [ends] on this process's monotonic time, marked before that read. The
 * handler runs under a deadline of [left]: from [until] on another process may report the call's outcome unknown, so
 * a handler that is still running at [ends] never ends the call completed or failed.
 */
internal class LeaseDeadline(val until: Instant, val left: Duration, val ends: TimeMark)

/**
 * The lease an approval call's start records when the caller gives none: the run timeout, which bounds the tool,
 * plus a margin for the store writes around it; an agent without a run timeout gets [DEFAULT_APPROVAL_LEASE].
 */
internal fun approvalLease(runTimeout: Duration?): Duration = (runTimeout ?: DEFAULT_APPROVAL_LEASE) + APPROVAL_LEASE_MARGIN

internal val DEFAULT_APPROVAL_LEASE: Duration = 10.minutes
internal val APPROVAL_LEASE_MARGIN: Duration = 30.seconds

/** What the model reads for a call whose approval [approvalId] was denied, with the rejection's [message] and not who denied it. */
internal fun denialText(approvalId: String, message: String?): String =
    "Error: tool call denied: approval '$approvalId' was denied" + (message?.let { ": $it" } ?: "")

/** The approval a call runs under and the execution store's clock, for a tool that admits only with its approval in hand. */
internal class HeldApproval(val approval: ApprovalRecord, val now: suspend () -> Instant)

/**
 * What the model reads before the result of a call that ran with the arguments [approval]'s decider gave in place of
 * the model's, so it does not take the result for its own call's or make that call again; it does not name the decider.
 */
internal fun editNotice(approval: ApprovalRecord): String =
    "Note: an approver changed this call's arguments before approving it, so the tool ran with " +
        "${approval.editedArguments} instead of the arguments in your call. This was intended; do not repeat your " +
        "original call.\n\n"

/** What the model reads before the refusal of a call whose arguments [approval]'s decider changed. */
internal fun editRefusedNotice(approval: ApprovalRecord): String =
    "Note: an approver changed this call's arguments to ${approval.editedArguments} before approving it, " +
        "and the call with them was refused, so nothing ran.\n\n"

/** What the model reads, and the stream sends, for a call whose approval [approvalId] expired before the call ran. */
internal fun approvalExpiredText(approvalId: String?): String =
    "Error: tool call denied: approval '$approvalId' expired before the call ran, so it did not run. Ask again if it " +
        "is still wanted."

/**
 * What an approval call of the agent loop came to: an approval of [Ready.binding] permits it now, it waits for a
 * person, or it is over with [Done.result].
 */
internal sealed interface LoopApproval {
    class Ready(val binding: ApprovalBinding) : LoopApproval
    class Waiting(val approval: ApprovalRecord) : LoopApproval

    /**
     * The call has its [result]: settled now, or [readBack] from its step, whose end was told when it was stored. [key] is the
     * one the gate gave a call that this process made.
     */
    class Done(val result: ToolResult, val readBack: Boolean = false, val key: String? = null) : LoopApproval
}

/** The application's rule for who may decide an approval: the approval and the decider's principal. */
internal typealias ApproverRule = suspend (ApprovalRecord, String) -> Boolean

/**
 * Runtime side of callAfterApproval; [gated] runs the call of a step through the tool pipeline and calls its hook after
 * the gate allowed it, and a hook result replaces the run. An approved call is held to its tool's limits,
 * except those named in [overLimit], which the person who approved it was told it goes over.
 */
internal class ApprovalCalls(
    private val defaultLease: Duration,
    private val overLimit: Set<String> = emptySet(),
    private val gated: suspend (ToolCall, StepKey, suspend (ToolCallRequest) -> ApprovalStep) -> ToolResult,
) {
    private sealed interface Decision {
        class Settled(val result: ToolResult, val event: OperationEvent) : Decision
        class Wait(val approval: ApprovalRecord) : Decision
        class Run(val approval: ApprovalRecord) : Decision
    }

    suspend fun call(
        durable: DurableRunState?,
        id: String,
        version: Int,
        name: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: Instant,
        approvers: ApproverRule?,
        lease: Duration?,
    ): ApprovalCall {
        require(lease == null || lease.isPositive()) {
            "callAfterApproval '$id' got lease $lease, which is not positive, so nothing was written. Pass a lease " +
                "longer than the tool can run, or none to take the agent's run timeout plus a margin."
        }
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "callAfterApproval '$id' needs an execution store, but this run scope has none, so no approval could be " +
                "recorded. Open the scope with runScope(executionStore, runId, context) using a stable run id.",
        )
        val step = StepKey(id, version)
        val callId = OperationId.ApprovalCall(state.runId, step).encoded
        val binding = ApprovalBinding(
            state.runId, step, name, canonicalArgumentsHash(arguments), principal, tenant, domainVersion,
        )
        return when (
            val outcome = settle(
                state, ToolCall(callId, name, arguments), step, binding, binding, editable = false, null, { expiresAt },
                approvers, lease, probe = false, mayRequest = true, expireUsed = false, rejections = emptyMap(),
            )
        ) {
            is LoopApproval.Waiting -> ApprovalCall.Waiting(outcome.approval)
            is LoopApproval.Done -> if (outcome.result.outcome == ToolCallOutcome.Unknown) {
                ApprovalCall.Unknown(step, unknownAt(state, step, outcome.key))
            } else {
                ApprovalCall.Done(outcome.result)
            }
            is LoopApproval.Ready -> throw IllegalStateException("An approval call that is not a probe always runs.")
        }
    }

    /** What is not known of the call of [step] that this process made under [key], with what the store holds of its start. */
    private suspend fun unknownAt(state: DurableRunState, step: StepKey, key: String?): WriteOutcome.Unknown {
        val record = try {
            state.mutex.withLock { state.loadOrCreate() }.startedToolRecord(step)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        return (record as? StepRecord.Started)?.unknownIn(state.runId)
            ?: WriteOutcome.Unknown(key ?: stepIntentId(state.runId, step), UnknownWhy.NoCheck, since = null, leaseUntil = null)
    }

    /**
     * One approval call of the agent loop, for model call [call] in step [step], whose results answer [call]'s id. While
     * [settling] the step it decides only: an approval that permits the call comes back [LoopApproval.Ready] and nothing
     * runs, one is requested when there is none to wait for, and a [binding] other than the one [settled] at the pause
     * refuses the step, or only the call when a write of the step ran before the turn stopped. Once the step's writes run
     * it never asks: a call without an approval that permits it now, its binding changed since included, is refused and
     * the refusal recorded. An approval of this binding that expired ends the call Expired instead of asking again, and
     * a rejection's [rejections] message, by approval id, is what the model reads. [requested] is the binding of the
     * model's call, which the approvals and [settled] are compared with; [call] and [binding] are what runs, the
     * approver's arguments in place of the model's when an approval of [requested] changed them and the tool is
     * [editable].
     */
    suspend fun inLoop(
        state: DurableRunState,
        call: ToolCall,
        step: StepKey,
        binding: ApprovalBinding,
        requested: ApprovalBinding,
        editable: Boolean,
        settled: ApprovalBinding?,
        expiresAt: suspend () -> Instant,
        approvers: ApproverRule,
        lease: Duration?,
        settling: Boolean,
        rejections: Map<String, TurnCheckpoint.Rejection>,
    ): LoopApproval {
        val stored = state.mutex.withLock { state.loadOrCreate() }
        // A rejection message counts only for the decider who gave it.
        val messages = rejections.filter { (id, rejection) -> stored.approvalRecord(id)?.decidedBy == rejection.by }
            .mapValues { it.value.message }
        return settle(
            state, call, step, binding, requested, editable, settled, expiresAt, approvers, lease,
            probe = settling, mayRequest = settling, expireUsed = true, rejections = messages,
        )
    }

    /**
     * The result the record of [step] gives [call], a call of a turn, or null while the step has none. What a call already
     * did is read, never decided again: the gate is not asked, and the record is compared only with the call's own tool and
     * arguments and, for a call a person was asked about, the binding [settled] at the pause, or its approval's without one.
     */
    suspend fun recorded(state: DurableRunState, call: ToolCall, step: StepKey, settled: ApprovalBinding?): LoopApproval.Done? {
        state.mutex.withLock {
            val stored = state.loadOrCreate()
            val record = stored.toolRecord(step) ?: return null
            val approved = settled ?: stored.approvals.lastOrNull { it.binding.step == step }?.binding
            if (approved != null) {
                val called = approved.withToolName(call.name).withArgumentsHash(canonicalArgumentsHash(call.arguments))
                requireBinding(state.runId, stored, record, called)
            } else {
                requireSameCall(state.runId, record, call)
            }
            return readBack(state, record, call.id)
        }
    }

    private suspend fun readBack(state: DurableRunState, record: StepRecord, callId: String): LoopApproval.Done {
        val result = replay(state, record, callId)
        state.recorder?.replayed(record.step, result.outcome)
        return LoopApproval.Done(result, readBack = true)
    }

    /**
     * A write of a turn that needs no person, recorded as [step] so a resumed turn never runs it twice: a recorded
     * result is read back for [call]'s id, a start without an end is StepRunning while its owner's lease is live and
     * StepOutcomeUnknown after it. [run] runs the call and calls its hook where the handler is called, which records
     * the start with this process as owner and [lease] as bound, and returns the lease the handler runs under, or null when
     * the call was refused: for a limit, or because an earlier request for the write is not settled ([unsettledRequest]).
     * The other hook records the end of a call whose handler completed or said nothing took effect.
     */
    suspend fun turnWrite(
        state: DurableRunState,
        call: ToolCall,
        step: StepKey,
        lease: Duration?,
        run: suspend (
            atHandler: suspend (ToolCallRequest, StepStart) -> LeaseDeadline?,
            atEnd: suspend (ToolEnd) -> Unit,
        ) -> ToolResult,
    ): ToolResult {
        val argumentsHash = canonicalArgumentsHash(call.arguments)
        val stored = state.mutex.withLock {
            val stored = state.loadOrCreate()
            // A step a person was asked about runs only under that person's approval, never as a plain write.
            if (stored.approvals.any { it.binding.step == step }) {
                throw changedSetup(
                    state.runId,
                    "its call '${call.id}' was paused for a person's approval, and this agent declares tool " +
                        "'${call.name}' without requireApproval",
                )
            }
            stored.toolRecord(step)?.let { record ->
                requireSameCall(state.runId, record, call)
                return replay(state, record, call.id).also { state.recorder?.replayed(step, it.outcome) }
            }
            stored
        }
        var started: RunningWrite? = null
        val start: suspend (ToolCallRequest, StepStart) -> LeaseDeadline? = { request, asked ->
            state.mutex.withLock {
                state.recorder?.useConfiguration()
                state.unsettledRequest(stored, step, call.name, argumentsHash, request.declaredIdempotencyKey)?.let { earlier ->
                    refuseOver(state, step, call.name, earlier, asked)
                    return@withLock null
                }
                val leaseUntil = state.store.now().plusMillis((lease ?: defaultLease).inWholeMilliseconds)
                val intent = buildJsonObject {
                    put("v", 1)
                    put("tool", call.name)
                    put("argumentsHash", argumentsHash)
                    asked.call?.let { put("call", it) }
                    put("idempotencyKey", request.idempotencyKey)
                    asked.claims.asIntent()?.let { put("limits", it) }
                    put("owner", state.owner)
                    put("leaseUntil", leaseUntil.toString())
                }
                if (startCounted(state, step, call.name, intent, asked)) leaseFrom(state, step, leaseUntil) else null
            }?.also { started = RunningWrite(call.name, request.idempotencyKey, state.runId, step) }
        }
        return run(start) { ended -> started?.let { recordEnd(state, step, it, ended) } }
    }

    /** Records that the write [step] was not sent, because the outcome of [earlier] is not known; the caller holds the state's mutex. */
    private suspend fun refuseOver(state: DurableRunState, step: StepKey, tool: String, earlier: UnsettledRequest, asked: StepStart) {
        state.wake()
        state.failStep(step, refusedStepPayload(tool, NOT_SENT_AGAIN))
        logNotSentAgain(state.runId, step, tool, earlier)
        asked.refused(StartRefusal(NOT_SENT_AGAIN, ToolDeniedException(tool, notSentAgainReason(earlier)), overLimit = false))
    }

    private suspend fun settle(
        state: DurableRunState,
        call: ToolCall,
        step: StepKey,
        binding: ApprovalBinding,
        requested: ApprovalBinding,
        editable: Boolean,
        settled: ApprovalBinding?,
        expiresAt: suspend () -> Instant,
        approvers: ApproverRule?,
        lease: Duration?,
        probe: Boolean,
        mayRequest: Boolean,
        expireUsed: Boolean,
        rejections: Map<String, String>,
    ): LoopApproval {
        state.mutex.withLock {
            val stored = state.loadOrCreate()
            stored.toolRecord(step)?.let {
                requireBinding(state.runId, stored, it, requested)
                return readBack(state, it, call.id)
            }
        }
        var decision: Decision? = null
        var started: RunningWrite? = null
        var key: String? = null
        val result = gated(call, step) { request ->
            key = request.idempotencyKey
            val decided = state.mutex.withLock {
                decide(
                    state, step, call.id, binding, requested, editable, settled, request, expiresAt, approvers, mayRequest,
                    expireUsed, rejections,
                )
            }
            decision = decided
            when (decided) {
                is Decision.Settled -> ApprovalStep(decided.event, decided.result)
                is Decision.Wait ->
                    ApprovalStep(null, ToolResult(call.id, "Waiting for approval '${decided.approval.approvalId}'.", isError = true))
                is Decision.Run -> if (probe) {
                    ApprovalStep(null, ToolResult(call.id, "Approved; runs when no other write of the step waits.", isError = true))
                } else {
                    val edited = decided.approval.editedArguments != null
                    ApprovalStep(
                        if (edited) OperationEvent.ApprovalEdited else OperationEvent.ApprovalGranted, null,
                        atHandler = { asked ->
                            state.mutex.withLock {
                                start(state, step, binding, request, decided.approval, approvers, lease ?: defaultLease, asked)
                            }?.also { started = RunningWrite(call.name, request.idempotencyKey, state.runId, step) }
                        },
                        atEnd = { ended -> started?.let { recordEnd(state, step, it, ended) } },
                        held = HeldApproval(decided.approval) { state.store.now() },
                        notice = if (edited) editNotice(decided.approval) else null,
                    )
                }
            }
        }
        when (val decided = decision) {
            is Decision.Wait -> return LoopApproval.Waiting(decided.approval)
            is Decision.Run -> if (probe) return LoopApproval.Ready(requested)
            else -> Unit
        }
        return LoopApproval.Done(result, key = key)
    }

    private suspend fun decide(
        state: DurableRunState,
        step: StepKey,
        callId: String,
        binding: ApprovalBinding,
        requested: ApprovalBinding,
        editable: Boolean,
        settled: ApprovalBinding?,
        request: ToolCallRequest,
        expiresAtOf: suspend () -> Instant,
        approvers: ApproverRule?,
        mayRequest: Boolean,
        expireUsed: Boolean,
        rejections: Map<String, String>,
    ): Decision {
        val stored = state.loadOrCreate()
        stored.toolRecord(step)?.let { record ->
            requireBinding(state.runId, stored, record, requested)
            val replayed = replay(state, record, callId)
            return Decision.Settled(replayed, replayedWith(replayed.outcome))
        }
        val approval = stored.approvals.lastOrNull { it.binding.step == step }
        if (settled != null && requested != settled) {
            if (mayRequest && !stored.wroteIn(step)) {
                throw bindingMismatch(state.runId, step, approval?.approvalId, settled.differencesFrom(requested))
            }
            return refuse(
                state, stored, step, requested.toolName, callId,
                "Error: tool call denied: KAIT-E126: the approval of this call no longer matches it: its principal, " +
                    "tenant or domain version changed after an earlier write of this step ran, so it did not run. Ask " +
                    "for it again if it is still wanted.",
            )
        }
        var now = state.store.now()
        val accepted = approval != null && approval.permits(binding, now) && accepts(approvers, approval)
        if (accepted && approvers != null) now = state.store.now() // the rule may have taken a while
        val edit = approval?.takeIf {
            it.editedArguments != null && it.binding == requested && it.state == ApprovalState.Approved &&
                now.isBefore(it.expiresAt)
        }
        return when {
            approval != null && approval.state == ApprovalState.Denied ->
                deny(state, stored, step, callId, approval, rejections[approval.approvalId])
            // Decided with changed arguments after this pass read the approval: the run pass reads them again.
            edit != null && editable && mayRequest && binding == requested -> Decision.Run(edit)
            edit != null && (!editable || binding.argumentsHash != edit.approvedBinding.argumentsHash) -> refuse(
                state, stored, step, requested.toolName, callId,
                "Error: tool call denied: approval '${edit.approvalId}' was given with changed arguments, but tool " +
                    "'${requested.toolName}' is not declared editable here, so the call did not run. Ask for it again " +
                    "if it is still wanted.",
            )
            edit != null && binding != edit.approvedBinding -> refuse(
                state, stored, step, requested.toolName, callId,
                "Error: tool call denied: the arguments an approver gave in approval '${edit.approvalId}' make " +
                    "the call act for another principal, tenant or domain version than the one approved, so it did " +
                    "not run. Ask for it again if it is still wanted.",
            )
            accepted && approval.permits(binding, now) -> Decision.Run(approval)
            expireUsed && approval != null && approval.binding == requested && !now.isBefore(approval.expiresAt) -> Decision.Settled(
                expire(state, stored, step, requested.toolName, callId, approval.approvalId), OperationEvent.ApprovalExpired,
            )
            !mayRequest -> refuse(
                state, stored, step, requested.toolName, callId,
                "Error: tool call denied: KAIT-E126: this call has no approval that permits it now, so it did not run.",
            )
            approval != null && approval.state == ApprovalState.Pending && approval.binding == requested &&
                now.isBefore(approval.expiresAt) -> Decision.Wait(approval)
            else -> {
                val expiresAt = expiresAtOf()
                if (approval != null && approval.binding == requested && !now.isBefore(approval.expiresAt) &&
                    !now.isBefore(expiresAt)
                ) {
                    throw ExecutionConflictException(
                        state.runId, ExecutionConflictReason.ApprovalExpired, step = step, approvalId = approval.approvalId,
                    )
                }
                require(now.isBefore(expiresAt)) {
                    "callAfterApproval '${step.id}' got expiresAt $expiresAt, which is not after the execution " +
                        "store's time $now, so no approval was requested. Pass the instant until which the data the approver " +
                        "sees stays valid, and refresh that data (a new quote and domainVersion) once it has passed."
                }
                val approvalId = UUID.randomUUID().toString()
                state.recorder?.useConfiguration()
                withStatus(state, stored, RunStatus.Waiting)
                state.version = state.store.requestApproval(requested.runId, approvalId, requested, expiresAt, state.version)
                Decision.Wait(ApprovalRecord(approvalId, requested, expiresAt, ApprovalState.Pending, null, null))
            }
        }
    }

    /**
     * Records the start of [step] with [intent], which holds what a call of [tool] counts toward its limits. False when the
     * store refused it because the total would go over one: nothing was started, and the step says why with the text the
     * model reads, after [notice], so that a resumed turn reads the same refusal. The caller holds the state's mutex.
     */
    private suspend fun startCounted(
        state: DurableRunState,
        step: StepKey,
        tool: String,
        intent: JsonObject,
        asked: StepStart,
        notice: String = "",
    ): Boolean {
        asked.claims.firstOrNull()?.let { state.requireTotals(it.key) }
        asked.sent()
        try {
            state.startStep(step, intent)
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.LimitReached) throw e
            asked.notTaken()
            // Another call may have ended since, and then no limit is over any more: the call was refused all the same.
            val enforced = asked.claims.filter { it.name !in overLimit }.ifEmpty { throw e }
            val limit = enforced.firstOrNull { goesOver(it, state.store.limitTotal(it.key)) } ?: enforced.first()
            val text = notice + limitReachedText(limit)
            state.failStep(step, refusedStepPayload(tool, text))
            asked.refused(StartRefusal(text, ToolDeniedException(tool, limitReachedReason(limit)), overLimit = true))
            return false
        }
        asked.taken()
        return true
    }

    /**
     * Records that the call is executing, at the point its handler is called, and returns the lease its handler runs
     * under, or null when the start was refused for a limit. Starting the step from the version this scope loaded is the
     * one write that uses the approval: of two processes that both found it valid, only one start succeeds. The approval
     * is checked again here, since time passed while the middleware ran: the rule is asked first, and the store's time is
     * read after it, so that an approval that expired while the rule was asked is not used.
     */
    private suspend fun start(
        state: DurableRunState,
        step: StepKey,
        binding: ApprovalBinding,
        request: ToolCallRequest,
        approval: ApprovalRecord,
        approvers: ApproverRule?,
        lease: Duration,
        asked: StepStart,
    ): LeaseDeadline? {
        state.loadOrCreate()
        state.recorder?.useConfiguration()
        val accepted = accepts(approvers, approval)
        val now = state.store.now()
        if (!approval.permits(binding, now)) {
            throw ExecutionConflictException(
                state.runId, ExecutionConflictReason.ApprovalExpired, step = step, approvalId = approval.approvalId,
            )
        }
        if (!accepted) {
            throw ExecutionConflictException(
                state.runId, ExecutionConflictReason.ApproverRefused, step = step, approvalId = approval.approvalId,
            )
        }
        val leaseUntil = now.plusMillis(lease.inWholeMilliseconds)
        val intent = buildJsonObject {
            put("v", 1)
            put("tool", binding.toolName)
            put("argumentsHash", binding.argumentsHash)
            asked.call?.let { put("call", it) }
            put("approvalId", approval.approvalId)
            put("idempotencyKey", request.idempotencyKey)
            asked.claims.asIntent(lifted = overLimit)?.let { put("limits", it) }
            put("owner", state.owner)
            put("leaseUntil", leaseUntil.toString())
        }
        val notice = if (approval.editedArguments != null) editRefusedNotice(approval) else ""
        val started = startCounted(state, step, binding.toolName, intent, asked, notice)
        state.woken = false
        if (!started) return null
        return leaseFrom(state, step, leaseUntil)
    }

    /**
     * The lease ending at [leaseUntil] of a step this process just started, read on the store's time. Only the owner
     * calls the handler, and only while its lease is live: after it, another process may report the outcome unknown,
     * so a lease already over refuses the call before the handler runs, and a live one bounds how long it may run.
     */
    private suspend fun leaseFrom(state: DurableRunState, step: StepKey, leaseUntil: Instant): LeaseDeadline {
        val read = TimeSource.Monotonic.markNow()
        val now = state.store.now()
        if (!now.isBefore(leaseUntil)) {
            throw stepConflict(state.runId, ExecutionConflictReason.StepOutcomeUnknown, step, startedHere = true, leaseUntil)
        }
        val left = java.time.Duration.between(now, leaseUntil).toKotlinDuration()
        return LeaseDeadline(leaseUntil, left, read + left)
    }

    /**
     * The rule's answer for whoever decided [approval]; without a rule, true for anyone but the principal the call is
     * for, so nobody approves their own call by default.
     */
    private suspend fun accepts(approvers: ApproverRule?, approval: ApprovalRecord): Boolean {
        val decider = approval.decidedBy
        return if (approvers == null) decider != approval.binding.principal else decider != null && approvers(approval, decider)
    }

    private suspend fun deny(
        state: DurableRunState,
        stored: StoredRun,
        step: StepKey,
        callId: String,
        approval: ApprovalRecord,
        message: String?,
    ): Decision {
        withStatus(state, stored, RunStatus.Running)
        val text = denialText(approval.approvalId, message)
        state.failStep(step, refusedStepPayload(approval.binding.toolName, text))
        return Decision.Settled(
            ToolResult(callId, text, isError = true).withOutcome(ToolCallOutcome.Rejected), OperationEvent.ApprovalDenied,
        )
    }

    /** Records that the call was refused with [text] without running, so that a resumed turn reads the same refusal. */
    private suspend fun refuse(
        state: DurableRunState,
        stored: StoredRun,
        step: StepKey,
        tool: String,
        callId: String,
        text: String,
    ): Decision {
        withStatus(state, stored, RunStatus.Running)
        state.failStep(step, refusedStepPayload(tool, text))
        return Decision.Settled(
            ToolResult(callId, text, isError = true).withOutcome(ToolCallOutcome.Rejected), OperationEvent.ApprovalDenied,
        )
    }

    /**
     * Records that the call of [step] ended because its approval [approvalId] expired before its handler was called, so that
     * the store takes the approval for expired with it, and returns what the model reads.
     */
    suspend fun expired(state: DurableRunState, step: StepKey, tool: String, callId: String, approvalId: String?): ToolResult =
        state.mutex.withLock { expire(state, state.loadOrCreate(), step, tool, callId, approvalId) }

    private suspend fun expire(
        state: DurableRunState,
        stored: StoredRun,
        step: StepKey,
        tool: String,
        callId: String,
        approvalId: String?,
    ): ToolResult {
        withStatus(state, stored, RunStatus.Running)
        val text = approvalExpiredText(approvalId)
        state.failStep(step, refusedStepPayload(tool, text))
        return ToolResult(callId, text, isError = true).withOutcome(ToolCallOutcome.Rejected)
    }

    /** Changes only the run's status: the application's state is written back as loaded, at the version it was loaded at. */
    private suspend fun withStatus(state: DurableRunState, stored: StoredRun, status: RunStatus) {
        if (stored.run.status != status) {
            state.version = state.store.saveRun(state.runId, status, stored.run.state, state.version)
        }
        state.woken = false
    }

    /**
     * Records in [step] what its call, [sent], ended with, though the call is cancelled meanwhile; an unknown outcome
     * leaves the step started. A run whose limit expired no longer names [sent] once its end is recorded.
     */
    private suspend fun recordEnd(state: DurableRunState, step: StepKey, sent: RunningWrite, end: ToolEnd) {
        val completed = when (end.result.outcome) {
            ToolCallOutcome.Completed -> true
            ToolCallOutcome.Failed, ToolCallOutcome.Rejected -> false
            ToolCallOutcome.Unknown, ToolCallOutcome.Cancelled -> return
        }
        val payload = toolStepPayload(end)
        recordKnownEnd {
            state.mutex.withLock { if (completed) state.completeStep(step, payload) else state.failStep(step, payload) }
        }
        currentCoroutineContext()[RunningCalls]?.ended(sent, recorded = true)
    }

    /** Refuses [record], of a write no person was asked about, for a [call] of another tool or other arguments. */
    private fun requireSameCall(runId: String, record: StepRecord, call: ToolCall) {
        val intent = record.intent as? JsonObject
        fun text(key: String) = (intent?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        val otherTool = text("tool").let { it != null && it != call.name }
        val otherArguments = text("argumentsHash").let { it != null && it != canonicalArgumentsHash(call.arguments) }
        if (otherTool || otherArguments) {
            val differences = listOfNotNull("tool".takeIf { otherTool }, "arguments".takeIf { otherArguments })
            throw bindingMismatch(runId, record.step, null, differences)
        }
    }

    /**
     * A step this call started names its approval in the intent, and its record is handed back only to a call with that
     * approval's binding: another principal, tenant, domain version or arguments gets a conflict and no result. When
     * the run does not hold that approval (a record written by hand), the tool and arguments hash in the intent must
     * match. A record without an approval id, a denial or one written by hand, is read by every call of the step.
     */
    private fun requireBinding(runId: String, stored: StoredRun, record: StepRecord, binding: ApprovalBinding) {
        val intent = record.intent as? JsonObject ?: return
        fun text(key: String) = (intent[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val approvalId = text("approvalId") ?: return
        val approval = stored.approvals.firstOrNull { it.approvalId == approvalId }
        val matches = if (approval != null) {
            approval.binding == binding &&
                text("argumentsHash").let { it == null || it == approval.approvedBinding.argumentsHash }
        } else {
            text("tool").let { it == null || it == binding.toolName } &&
                text("argumentsHash").let { it == null || it == binding.argumentsHash }
        }
        if (!matches) {
            val recorded = approval?.binding
                ?: binding.withToolName(text("tool") ?: binding.toolName).withArgumentsHash(text("argumentsHash") ?: binding.argumentsHash)
            // An intent that holds other arguments than its approval has the same binding as this call.
            throw bindingMismatch(runId, record.step, approvalId, recorded.differencesFrom(binding).ifEmpty { listOf("arguments") })
        }
    }

    /** What [record] holds for call [callId]; a step without an end throws its [startedConflict]. */
    private suspend fun replay(state: DurableRunState, record: StepRecord, callId: String): ToolResult = when (record) {
        is StepRecord.Started -> throw startedConflict(state.store, state.runId, record, state.startedHere(record.step))
        is StepRecord.Completed -> recordedResult(callId, record.result, completed = true)
        is StepRecord.Failed -> recordedResult(callId, record.error, completed = false)
    }
}

/**
 * Reads the [payload] of a step's end, which the application may have written by hand: [completed], the record's kind,
 * decides success, a failure is Rejected only when it says so in Kait's own shape, and a payload of any other shape is
 * the text. What stands beside the text in another form than Kait gives it is left out.
 */
internal fun recordedResult(callId: String, payload: JsonElement, completed: Boolean): ToolResult {
    val fields = (payload as? JsonObject)?.takeIf { (it["v"] as? JsonPrimitive)?.intOrNull == 1 }
    val rejected = (fields?.get("outcome") as? JsonPrimitive)?.contentOrNull == "rejected"
    val outcome = when {
        completed -> ToolCallOutcome.Completed
        rejected -> ToolCallOutcome.Rejected
        else -> ToolCallOutcome.Failed
    }
    val text = (fields?.get("text") as? JsonPrimitive)?.contentOrNull
        ?: (payload as? JsonPrimitive)?.contentOrNull
        ?: payload.toString()
    val content = fields?.let { runCatching { contentIn(it, text) }.getOrNull() } ?: ToolContent(text)
    return ToolResult(callId, "", isError = outcome != ToolCallOutcome.Completed).withContent(content).withOutcome(outcome)
}

/** What the tool call this record is of ended with, for call [callId]; null while it is started. */
internal fun StepRecord.toolEnd(callId: String): ToolEnd? {
    val payload = end ?: return null
    val full = (payload as? JsonObject)?.takeIf { it.numberField("v") == 1 }?.get("full") as? JsonObject
    return ToolEnd(
        recordedResult(callId, payload, completed = this is StepRecord.Completed),
        full.numberField("length")?.let { FullText(it, full.textField("text")) },
    )
}

/**
 * The conflict over step [record] of run [runId], started without an end: its outcome is unknown, unless the lease its
 * start recorded is still live at the store's time: then its owner may still be running the call. A step started
 * without a lease, as 0.1.0-alpha.1 or a hand-written record started it, is unknown at once. [startedHere] says that
 * the caller's own turn or scope started it.
 */
internal suspend fun startedConflict(
    store: ExecutionStore,
    runId: String,
    record: StepRecord.Started,
    startedHere: Boolean = false,
): ExecutionConflictException {
    val unknown = record.unknownIn(runId, if (leaseEnd(record) == null) null else store.now())
    val reason = if (unknown.why == UnknownWhy.StillRunning) ExecutionConflictReason.StepRunning else ExecutionConflictReason.StepOutcomeUnknown
    return stepConflict(runId, reason, record.step, startedHere, unknown.leaseUntil, unknown)
}

/** The conflict over started step [step], with what is known of its start. */
internal fun stepConflict(
    runId: String,
    reason: ExecutionConflictReason,
    step: StepKey,
    startedHere: Boolean,
    leaseUntil: Instant?,
    unknown: WriteOutcome.Unknown? = null,
): ExecutionConflictException = ExecutionConflictException(
    runId, reason, expectedVersion = null, actualVersion = null, step, approvalId = null, startedHere, leaseUntil, unknown,
)

/** The conflict over [record], started by run [runId] and left without an end, for a reader that knows nobody is still at it. */
internal fun openStepConflict(runId: String, record: StepRecord.Started, startedHere: Boolean): ExecutionConflictException =
    stepConflict(
        runId, ExecutionConflictReason.StepOutcomeUnknown, record.step, startedHere, leaseEnd(record), record.unknownIn(runId),
    )

/** The end of the lease started step [record] recorded for its owner; null when it recorded none that can be read. */
internal fun leaseEnd(record: StepRecord.Started): Instant? {
    val intent = record.intent as? JsonObject ?: return null
    if (intent["owner"] == null) return null
    return (intent["leaseUntil"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        ?.let { runCatching { Instant.parse(it) }.getOrNull() }
}
