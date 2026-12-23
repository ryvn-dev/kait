package dev.ryvn.kait

import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.time.Duration

/**
 * Experimental run scope: plain Kotlin strategies use managed model/tool
 * operations without entering the ReAct loop. The scope is a run for the
 * agent's middleware: beforeAgent runs once before the block and afterAgent
 * once after it with its [RunEnd] (Completed, Failed, Cancelled, or Failed
 * with [KaitTimeoutException] when the scope's deadline expired), and each
 * model port call runs between beforeModel and afterModel, with
 * wrapModelCall/wrapToolCall, gate, budget, timeout, retries,
 * provider-attempt limits, and usage accounting. A scope has no conversation
 * and no checkpointer: beforeAgent and afterAgent see no messages, the
 * scope's step counter and usage, and a state they return is not used; the
 * Completed result has empty text and messages. [model] and [tools] run
 * only inside the scope: from its block or coroutines the block starts, such
 * as `coroutineScope { async { } }`, which stay under the same limits. Called
 * after the block returned or from a coroutine outside it (another
 * CoroutineScope, GlobalScope, runBlocking or NonCancellable) they throw
 * [KaitConfigurationException] KAIT-E125 and call nothing.
 */
@ExperimentalKaitApi
public abstract class KaitRunScope<C> {
    /** Identity of this run scope. */
    public abstract val runId: String

    /**
     * Model operations; each call is the next model step, counted from 0. [ModelPort.guarantees] says what the runtime
     * enforces. beforeModel sees the request's messages and may change what is sent; afterModel sees them with the
     * answer, its last new assistant message is what the call returns (other message edits are not kept), and a reask
     * asks again within the same call and step, up to maxReasks, then throws [AnswerRejectedException]. A refusal is
     * returned without afterModel.
     */
    public abstract val model: ModelPort

    /**
     * Tool operations; [ToolPort.guarantees] says what the runtime enforces. As in the agent loop, a call to a tool
     * that the model request of the same step did not offer is refused with a `Rejected` result and never runs; at a
     * step with no model call, every agent tool may be called.
     */
    public abstract val tools: ToolPort

    /** Usage recorded by managed model calls in this scope so far. */
    public abstract val usage: Usage

    /**
     * Child scope: a new random [runId], which labels its model and tool calls ([KaitRun.runId],
     * [ToolCallRequest.runId]), and the same managed operations, usage meter, model step counter, deadline, provider
     * attempt limit and durable state. It is its own run for the middleware: its beforeAgent and afterAgent run under
     * its run id, inside the parent's, with the shared step counter and usage, and its [KaitRun.attributes] are new.
     * Tool calls keep the root scope's operation ids: `rootRunId:step:index` (`rootRunId:<step id>@<version>:step:index`
     * inside a durable step), from the run id of the scope opened by runScope (the store run id when it has a store)
     * and the caller's step and index, which is also a write's idempotency key under [WriteRepeat.NewWrite]. So two child
     * scopes naming the same step and index repeat one call under one key, and naming a different tool or different
     * arguments there throws KAIT-E215.
     */
    @ExperimentalKaitApi
    public abstract suspend fun <T> childScope(block: suspend KaitRunScope<C>.() -> T): T

    /**
     * Experimental durable step: records intent in the execution store before
     * running [block], then the value it returned or its failure. The step is
     * bound to [boundTo], the input its work is for (an order, an amount, a
     * request id): the canonical hash of `{"boundTo":<value>}`, as
     * [canonicalArgumentsHash] computes it, is stored in the intent as
     * `"boundTo":"sha256:..."`. A call whose [boundTo] hashes differently from
     * the recorded one, or a record without that hash (written by hand without
     * it, or by an earlier alpha, which this one does not migrate), throws
     * [KaitConfigurationException] KAIT-E133 before [block] runs or a recorded
     * result is returned, whatever state the step is in. Bind a step whose work
     * depends on no input to a constant naming that work. A completed step
     * returns the stored result without running [block] again; a failed step
     * rethrows [DurableStepFailedException]; a step left started has an unknown
     * outcome and throws [ExecutionConflictException] (`StepOutcomeUnknown`)
     * instead of running again, or `StepRunning` while its block still runs in
     * this process. A started step may still be running in another process:
     * reconcile it only as [ExecutionStore.listResumableRuns] says, or under a
     * run lease ([RunLeases]), which checks the lease after recording the start
     * and before entering [block] or returning a recorded result. When someone else recorded the
     * step's outcome while [block] ran, recording this call's value or failure
     * throws [ExecutionConflictException] (KAIT-E126), though the block's effect
     * happened; the record keeps the other writer's outcome.
     * What [block] throws decides the record, by the rule a write tool follows. A [ToolException] says nothing took
     * effect, and a [ToolDeniedException] or [KaitConfigurationException] says Kait refused a call before it ran: each
     * is recorded as the step's failure and rethrown. Any other exception (an I/O failure, a timeout the block set
     * itself, a failed model call) says nothing about the effect, so the step stays started and this call throws
     * [UnknownToolOutcomeException] (KAIT-E123) with it as the cause, the step's [id] as its `toolName` and
     * `<run id>:<id>@<version>` as its `intentId`: ask the other system, then reconcile the step either way. Throw
     * [ToolException] where you know nothing happened. Cancellation mid-block, a [KaitException] with outcome
     * `UnknownOutcome`, a fatal JVM error, and any exception thrown once the run lease was lost leave the step started
     * too and are rethrown. After a write in the block completed or ended with an unknown outcome, every exception
     * leaves it started, [ToolException] included. Every write Kait
     * runs in the block's coroutines is noted, whichever agent runs it: through
     * [tools], a nested `invoke`, `stream` or structured call, a nested run scope or
     * durable step, and coroutines the block starts. When one ended with outcome
     * [ToolCallOutcome.Unknown] and the block then returns normally, the step is not
     * recorded completed but stays started, and this call throws
     * [UnknownToolOutcomeException] (KAIT-E123) with the first such write's tool name
     * and idempotency key, whatever `throwOnToolError` says and whatever the block
     * returns; reconcile the step by that key. A write in a coroutine that does not
     * inherit the block's context (another CoroutineScope, GlobalScope, a
     * [RunRegistry] run) is not seen. A
     * value [serializer] cannot encode throws [KaitConfigurationException]
     * KAIT-E132 and leaves the step started, since its effect may have happened.
     * A recorded result that is not `{"v":1,"result":<value>}` with a value
     * [serializer] decodes throws KAIT-E132 without running [block]. A result that is a
     * JsonElement is recorded with its numbers as written, 19.90 as 19.90, and so is a [ToolCall]'s
     * arguments; a JsonElement inside a class of your own is recorded as its serializer writes it, 19.90 as
     * 19.9, and an approval bound to one spelling does not permit the other. Requires a
     * scope opened with an execution store and a stable run id. A write tool declared
     * with [WriteRepeat.NewWrite] may be called through [tools] only in here. A tool
     * call in here gets the operation id `runId:<id>@<version>:step:index`, so no
     * other step or [version] shares its key; this step's record, not the key,
     * keeps the call from running again once the step completed.
     */
    @ExperimentalKaitApi
    public abstract suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /** Experimental durable step bound to [boundTo], with the serializer for [T] inferred; see the serializer overload. */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer<T>(), block)

    /**
     * Experimental durable step bound to the string [boundTo] (the same binding as `JsonPrimitive(boundTo)`), with the
     * serializer for [T] inferred; see the serializer overload.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: String,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, JsonPrimitive(boundTo), serializer<T>(), block)

    /**
     * Experimental: [durableStep] that may run [block] again when it fails without saying whether its effect happened,
     * the failures that otherwise leave the step started at once. By passing [ToolRetryPolicy.Transient] you say
     * [block] is safe to repeat, as a write tool does with its key function: send the same idempotency key on every
     * attempt. Every attempt runs inside the one recorded start, so nothing is recorded between them, and one that
     * returns completes the step.
     *
     * A failure that says nothing took effect ([ToolException], a denial, a configuration error) is never retried;
     * neither is a cancellation, a [KaitException] with outcome `UnknownOutcome`, a failure caused by a protocol or
     * certificate error, or any failure after a write in [block] ended unknown. A write of a nested run that completed
     * under [WriteRepeat.NewWrite] stops the retries too, since the next attempt would send another key. The waits are
     * those of a tool's retry; one that would outlive the run is not started, and under a run lease each retry first
     * checks the lease.
     * After the last attempt the step stays started and this call throws [UnknownToolOutcomeException] (KAIT-E123)
     * with the last failure as its cause and the earlier ones suppressed into that; so it does when a later attempt
     * says nothing took effect, because an earlier one may have. A run scope that cannot retry throws
     * UnsupportedOperationException for anything but [ToolRetryPolicy.Never], before anything runs.
     */
    @ExperimentalKaitApi
    public open suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        if (retry != ToolRetryPolicy.Never) {
            throw UnsupportedOperationException(
                "This run scope cannot retry a durable step, so step '$id' was not started; call durableStep on a run " +
                    "scope from Kait's runtime, or without a retry policy.",
            )
        }
        return durableStep(id, version, boundTo, serializer, block)
    }

    /** Experimental durable step with [retry] and the serializer for [T] inferred; see the serializer overload. */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        retry: ToolRetryPolicy,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer<T>(), retry, block)

    /** Experimental durable step with [retry], bound to the string [boundTo]; see the serializer overload. */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: String,
        retry: ToolRetryPolicy,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, JsonPrimitive(boundTo), serializer<T>(), retry, block)

    /**
     * Experimental: calls tool [toolName] with [arguments] as durable step [id] at [version], only once a person approved
     * exactly this call. Only this call asks for the approval: declare the tool with `requireApproval` too, or a model of
     * the same agent that calls it runs it with no approval. Each call first runs the tool's allow check and the agent's restrictions with this scope's
     * context, so authority comes from the current process, never from the store; a rejection there is returned and
     * not recorded. Then, by the step's approval:
     * - none, expired, or bound to other arguments, [principal], [tenant] or [domainVersion]: the old approval is never
     *   used; a new one expiring at [expiresAt] is recorded, the run is saved as waiting, and [ApprovalCall.Waiting]
     *   is returned. An [expiresAt] that has passed requests nothing: when this call's own approval has expired too,
     *   that throws [ExecutionConflictException] (KAIT-E126, [ExecutionConflictReason.ApprovalExpired]), so refresh the
     *   data and pass a new expiry; with no such approval it throws IllegalArgumentException, a caller bug;
     * - pending for this call: [ApprovalCall.Waiting] with it again;
     * - denied: the step is recorded as failed and the denial is returned as a rejected result, now and on every resume;
     * - approved and [ApprovalRecord.permits] this call at [ExecutionStore.now]: the call goes through `wrapToolCall`
     *   middleware, and where the tool's handler is called the approval is checked again and the step is started from
     *   the run version this scope loaded, in one compare-and-set write that records the approval id, so of two
     *   processes only one starts it; the tool runs once with idempotency key `<runId>:<id>@<version>` unless it
     *   declares its own, and its result is recorded. A middleware that answers without calling the handler, or throws
     *   before it, starts no step: its answer is returned and not recorded, and the approval stays usable.
     * Expiry is always checked at the store's time, [ExecutionStore.now]; the agent builder's clock is not read. This
     * call uses an approval decided by anyone but [principal]: an approval the requester approved is not used, and a new
     * pending approval is requested, as for a decider a rule refuses; the requester may still deny. The overload with an
     * approver rule decides who may instead, and a rule that accepts everyone lets the requester approve too.
     * A recorded step returns its stored result without the tool or the gate running again, only to a call with the
     * binding of the approval the step names; any other call throws [ExecutionConflictException]
     * ([ExecutionConflictReason.ApprovalBindingMismatch]) and gets no result. A recorded denial names no approval and
     * is returned to every call of the step. A step started but not
     * recorded (the process stopped between the call and saving its result) has an unknown outcome and throws
     * [ExecutionConflictException]; once the process that started it is gone (see [ExecutionStore.listResumableRuns]),
     * ask the other system with the idempotency key and record the outcome with [ExecutionStore.completeStep] or
     * [ExecutionStore.failStep], which the next call returns as the tool result. Two
     * processes resuming one run at once: one proceeds and the other gets [ExecutionConflictException]. Tool outcomes
     * are returned, not thrown, whatever `throwOnToolError` says. The binding names the tool only by [toolName]: if
     * another tool is registered under that name when the run resumes, the approval applies to it (its own allow
     * check still runs); include a tool version in [domainVersion] to rule that out. Call it in the scope, not inside
     * [durableStep]. Requires a scope opened with an execution store. Approvals are records of their own in that
     * store, never part of the run's state: the step's approval is the last [ApprovalRecord] requested for its
     * [StepKey], and the step's intent names the approval that started it. This call never reads or changes
     * [RunSnapshot.state]; it changes only the run's status, saving the state as loaded, so the state may hold any JSON
     * and an application's own [ExecutionStore.saveRun] never erases or alters a pending or decided approval.
     */
    @ExperimentalKaitApi
    public abstract suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: Instant,
    ): ApprovalCall

    /**
     * Experimental: [callAfterApproval] that uses an approval only when the application's [approvers] rule accepts
     * whoever decided it, the same rule `ExecutionStore.decideApproval` takes. The rule is asked where the approval is
     * read and again where the tool's handler is called. An approval approved by a decider the rule refuses is not used:
     * a new pending approval is requested and [ApprovalCall.Waiting] returns it. A denial is final whoever decided it.
     * A null [approvers], as the call without it, lets anyone but [principal] approve; pass `{ _, _ -> true }` to let
     * the requester approve their own call.
     *
     * [lease] is the length of the lease the step start records: the one store write that starts the step and uses
     * the approval also records an owner and a lease end, [lease] after [ExecutionStore.now]. Only that process calls
     * the tool's handler, and only while the lease is live: a handler still running when the lease ends is cancelled,
     * retries included, and the call's outcome is unknown whatever it then returns or throws, though the tool's own
     * remote side, or a handler blocking its thread, may still act. Any other
     * process that resumes the run meanwhile gets [ExecutionConflictException] ([ExecutionConflictReason.StepRunning])
     * and reports no unknown outcome until the lease has ended. A null [lease] is the agent's run timeout plus 30
     * seconds, or 10 minutes and 30 seconds for an agent without one; pass one longer than the tool can run, its
     * timeout and retries included. A [lease] that is
     * not positive throws IllegalArgumentException before anything is written. A run scope that cannot check a rule
     * or record a lease throws UnsupportedOperationException for a non-null one.
     */
    @ExperimentalKaitApi
    public open suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: Instant,
        approvers: (suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean)? = null,
        lease: Duration? = null,
    ): ApprovalCall {
        if (approvers != null || lease != null) {
            throw UnsupportedOperationException(
                "This run scope cannot check an approver rule or record a lease, so no approval was read or used; call " +
                    "callAfterApproval on a run scope from Kait's runtime.",
            )
        }
        return callAfterApproval(id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt)
    }

    /**
     * Bounds [block] by [timeout]; expiry throws [KaitTimeoutException] (KAIT-E103) with `perModelCall = false`, the
     * same code and flag as a whole-run timeout, so a caller that must tell them apart catches it around this call.
     * Only this deadline's own expiry becomes that error: a timeout inside [block] that expires first throws its own
     * `TimeoutCancellationException` through this call unchanged.
     */
    @ExperimentalKaitApi
    public suspend fun <T> withDeadline(
        timeout: Duration,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val finished = withTimeoutOrNull(timeout) { DeadlineResult(block()) } ?: throw KaitTimeoutException(timeout)
        return finished.value
    }
}

private class DeadlineResult<T>(val value: T)

/** Experimental: what [KaitRunScope.callAfterApproval] did; a sealed result, so waiting cannot be mistaken for a tool result. */
@ExperimentalKaitApi
public sealed class ApprovalCall {
    /** The step has a result: the tool ran now or in an earlier process, the gate rejected the call, or the approver denied it. */
    public class Done(
        /** The tool result; [ToolResult.outcome] says which. */
        public val result: ToolResult,
    ) : ApprovalCall()

    /** The run is saved as waiting for [approval]; return from the scope and open it again with the same run id after the decision. */
    public class Waiting(
        /** The pending approval to decide with [ExecutionStore.decideApproval]. */
        public val approval: ApprovalRecord,
    ) : ApprovalCall()
}
