package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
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
     * Experimental durable step: [block] is entered only when the store has no record of step [id] at [version]. One that
     * fails without saying whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * A completed step returns the stored result without running [block] again; a failed step rethrows
     * [DurableStepFailedException]; a step left started has an unknown outcome and throws [ExecutionConflictException]
     * (KAIT-E126, `StepOutcomeUnknown`) instead of running again until you reconcile it, or `StepRunning` while its block
     * still runs in this process. That does not make the effect happen exactly once: a step whose process stopped may or
     * may not have taken effect, so pass the other system an idempotency key. A model call or a lookup, which may run
     * again, belongs in a [readStep]. Kait records intent in the execution store before
     * running [block], then the value it returned or its failure. The step is
     * bound to [boundTo], the input its work is for (an order, an amount, a
     * request id): the canonical hash of `{"boundTo":<value>}`, as
     * [canonicalArgumentsHash] computes it, is stored in the intent as
     * `"boundTo":"sha256:..."`. A call whose [boundTo] hashes differently from
     * the recorded one, or a record without that hash (written by hand without
     * it, or by an earlier alpha, which this one does not migrate), throws
     * [KaitConfigurationException] KAIT-E133 before [block] runs or a recorded
     * result is returned, whatever state the step is in. Bind a step whose work
     * depends on no input to a constant naming that work.
     * A started step may still be running in another process:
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

    /**
     * Experimental durable step bound to [boundTo], with the serializer for [T] inferred. A [block] that fails without
     * saying whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     * A recorded result is returned without running [block], and a step started without a recorded end throws KAIT-E126 and
     * is not run again. The serializer overload has all the rules.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer<T>(), block)

    /**
     * Experimental durable step bound to the string [boundTo], as to `JsonPrimitive(boundTo)`. A [block] that fails without
     * saying whether its effect happened leaves the outcome unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     * A recorded result is returned without running [block], and a step started without a recorded end throws KAIT-E126 and
     * is not run again. The serializer for [T] is inferred; the serializer overload has all the rules.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: String,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, JsonPrimitive(boundTo), serializer<T>(), block)

    /**
     * Experimental: [durableStep] that may run [block] again when it fails without saying whether its effect happened.
     * After the last attempt the outcome is unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * Without [retry] such a failure leaves the step started at once. By passing [ToolRetryPolicy.Transient] you say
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

    /**
     * Experimental durable step with [retry] and the serializer for [T] inferred; see the serializer overload. After the
     * last attempt that does not say whether its effect happened the outcome is unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        retry: ToolRetryPolicy,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, boundTo, serializer<T>(), retry, block)

    /**
     * Experimental durable step with [retry], bound to the string [boundTo]; see the serializer overload. After the last
     * attempt that does not say whether its effect happened the outcome is unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        boundTo: String,
        retry: ToolRetryPolicy,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, JsonPrimitive(boundTo), serializer<T>(), retry, block)

    /**
     * Experimental read step: runs [block], work without an outside effect such as a model call or a lookup, and records
     * only how it ended, so [block] may run again. A later call of [id] at [version] with the same [boundTo] returns the
     * recorded result without running [block], also after the run finished. Until an end is recorded, every call runs
     * [block] from its beginning: after a crash, a cancellation, a failure that is not final, or a save the store did not
     * take. The model may be billed again at every crash, without a bound across process deaths. Use [durableStep] for
     * work that writes.
     *
     * No write runs in [block]: a write tool or child agent called in the block's coroutines, through [tools], a nested
     * agent or run scope, [Tool.admit], [ManagedTool] or [asUnmanagedPort], throws [KaitConfigurationException] KAIT-E146
     * before its allow check is asked, and so do [durableStep], [turnStep] and [callAfterApproval]. A coroutine that does not
     * inherit the block's context (another CoroutineScope, GlobalScope, runBlocking, a [RunRegistry] run) and an effect your own code
     * has are not seen. A read step may hold other read steps, and a durable step may hold read steps.
     *
     * Before [block] runs, and before each repeat, the run must be open and still this scope's: a finished run throws
     * [ExecutionConflictException] `RunFinished`, a run another process moved on `StaleVersion`, and under a run lease
     * ([RunLeases]) the lease is checked. Without a lease a run has no owner, so two processes may both run [block]; the
     * store keeps the end that arrives first. Give each parallel branch its own [id]: a call of a step whose block is
     * running in this process throws `StepRunning`.
     *
     * [retry] bounds how often one call runs [block]: once with [ToolRetryPolicy.Never], or up to `maxAttempts` times
     * with [ToolRetryPolicy.Transient], by the rule and the waits of a tool's retry. How [block] ended decides the record:
     * - it returned: the value is recorded, encoded by [serializer], with the hash of [boundTo] as [durableStep] computes
     *   it. A value that cannot be encoded is recorded as a failure and throws KAIT-E132;
     * - it threw [ToolException] or [ToolDeniedException], or every attempt of [ToolRetryPolicy.Transient] failed: that is
     *   final. It is recorded and rethrown, and later calls throw [ReadStepFailedException] (KAIT-E148);
     * - it threw anything else, or was cancelled: nothing is recorded, the exception is rethrown, and the next call runs
     *   [block] again.
     * When [block] ended and the store does not take the record, this throws [ReadStepNotStoredException] (KAIT-E147):
     * done, not stored, and it may run again.
     *
     * A record of other input, or one that a durable step or an approval call wrote under this [id] and [version], throws
     * KAIT-E133 and runs nothing, and those refuse a read step's record in turn. Requires a scope opened with an
     * execution store and a stable run id (KAIT-E210). A run scope that has no read steps throws
     * UnsupportedOperationException before anything runs.
     */
    @ExperimentalKaitApi
    public open suspend fun <T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = throw UnsupportedOperationException(
        "This run scope has no read steps, so the block of step '$id' did not run; call readStep on a run scope from " +
            "Kait's runtime.",
    )

    /**
     * Experimental read step bound to [boundTo], with the serializer for [T] inferred: a recorded result is returned
     * without running [block], until an end is recorded every call runs [block] again, and no write tool runs in it. The
     * serializer overload has all the rules.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> readStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = readStep(id, version, boundTo, serializer<T>(), retry, block)

    /**
     * Experimental read step bound to the string [boundTo] (the same binding as `JsonPrimitive(boundTo)`), with the
     * serializer for [T] inferred: a recorded result is returned without running [block], until an end is recorded every
     * call runs [block] again, and no write tool runs in it. The serializer overload has all the rules.
     */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> readStep(
        id: String,
        version: Int,
        boundTo: String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = readStep(id, version, JsonPrimitive(boundTo), serializer<T>(), retry, block)

    /**
     * Experimental turn step: runs one turn of the scope's agent, started with [message] for [owner], as step [id] at
     * [version] of this run, and returns what the turn came to. The turn may ask its model, write with its tools and wait for a
     * person, as one begun with [Agent.start]. Every later entry of the run calls the same [turnStep] and finds the same turn:
     * - it completed: [Turn.Completed] is read from the step, without a model call. That one has the answer and the run id
     *   alone, no messages and no usage;
     * - it waits: [Turn.AwaitingApproval] with the same approvals again, and nothing runs. Record decisions with
     *   [Agent.decide], which takes the returned [Turn.runId], and open the scope again; the turn goes on from there;
     * - it stopped on the way, with its process or with a failure that keeps a turn: it goes on from what it recorded. A write
     *   it recorded never runs again, and one without a known outcome throws KAIT-E126 at every entry, naming the turn's run
     *   and the step to reconcile there;
     * - it failed for good: the first call throws the failure and records the step as failed, and later ones throw
     *   [DurableStepFailedException] (KAIT-E127), which names the write tools that took effect. For a new try use a new
     *   [version] once you know that repeating them is right;
     * - someone asked for this run to stop: [Turn.Stopped]. A step that has not started yet throws KAIT-E126
     *   (`StopRequested`) instead.
     *
     * The turn is a run of its own, whose id follows from this run's id, [id] and [version]; [Turn.runId] names it. The step is
     * bound to [message] and [owner], so another one throws KAIT-E133: keep a message that a model wrote in a [readStep]. An
     * agent with other tools than the turn began with throws KAIT-E221. The turn counts toward its own agent's limits, the
     * scope's timeout bounds the whole entry, and one run holds at most 64 turn steps (`LimitReached`).
     *
     * One worker at a time runs the turn: a second one gets `StepRunning`. The scope needs an execution store with run leases,
     * such as `InMemoryExecutionStore` or `JdbcExecutionStore`, and the agent the same instance (KAIT-E210, KAIT-E220). In the
     * block of a [readStep] this throws KAIT-E146 and in that of a [durableStep] KAIT-E254, before anything is written. A run
     * scope that has no turn steps throws UnsupportedOperationException.
     */
    @ExperimentalKaitApi
    public open suspend fun turnStep(id: String, version: Int, message: String, owner: TurnOwner): Turn = throw UnsupportedOperationException(
        "This run scope has no turn steps, so no turn of step '$id' ran; call turnStep on a run scope from Kait's runtime.",
    )

    /**
     * Experimental [turnStep] whose turn runs on [agent] instead of the scope's own. It is built with `createAgent { }`
     * (KAIT-E219), has the scope's store as its `executionStore`, and gets the scope's context.
     */
    @ExperimentalKaitApi
    public open suspend fun turnStep(id: String, version: Int, agent: Agent<C>, message: String, owner: TurnOwner): Turn = throw UnsupportedOperationException(
        "This run scope has no turn steps, so no turn of step '$id' ran; call turnStep on a run scope from Kait's runtime.",
    )

    /**
     * Experimental, for a runtime only: runs [block] so that no write tool runs in its coroutines. [Tool.admit] and
     * [ToolAdmission.Admitted.execute] answer each one with the [refusal] of its name, before its allow check is asked.
     */
    @ExperimentalKaitApi
    protected suspend fun <T> refusingWrites(
        refusal: (toolName: String) -> KaitConfigurationException,
        block: suspend () -> T,
    ): T = withoutWrites(refusal, block)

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
            .withBound("withDeadline", "Its block had not ended. Raise the timeout passed to withDeadline, or shorten the block.")
        return finished.value
    }
}

private class DeadlineResult<T>(val value: T)

/** Marks the coroutines of a block in which no write tool runs; [refusal] says why, by the tool's name. */
private class WritesRefused(val refusal: (toolName: String) -> KaitConfigurationException) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<WritesRefused>
}

/**
 * Experimental runtime seam, not for applications: runs [block] so that no write tool runs in its coroutines, for a scope
 * that is no [KaitRunScope]. [Tool.admit] and [ToolAdmission.Admitted.execute] answer each one with the [refusal] of its name.
 */
@ExperimentalKaitApi
public suspend fun <T> withoutWrites(
    refusal: (toolName: String) -> KaitConfigurationException,
    block: suspend () -> T,
): T = withContext(WritesRefused(refusal)) { block() }

/** Why [tool] must not run in the current coroutine, a write in a block that has none; null when it may. */
internal suspend fun writeRefusal(tool: Tool): KaitConfigurationException? =
    if (tool.writes) currentCoroutineContext()[WritesRefused]?.refusal?.invoke(tool.name) else null

/** Experimental: what [KaitRunScope.callAfterApproval] did; a sealed result, so waiting cannot be mistaken for a tool result. */
@ExperimentalKaitApi
public sealed class ApprovalCall {
    /**
     * The call was answered, which does not say that the tool took effect. Read [ToolResult.outcome] of [result] before
     * treating the call as finished:
     * - [ToolCallOutcome.Completed]: the tool returned, now or in an earlier process;
     * - [ToolCallOutcome.Failed]: it failed; a write ends so when its handler said that nothing took effect;
     * - [ToolCallOutcome.Rejected]: the call was refused, such as by the gate or by the approver.
     *
     * A write that may have taken effect is [Unknown] and never this.
     */
    public class Done(
        /** What the tool returned, or why there is no such result; [ToolResult.outcome] says which. */
        public val result: ToolResult,
    ) : ApprovalCall()

    /** The run is saved as waiting for [approval]; return from the scope and open it again with the same run id after the decision. */
    public class Waiting(
        /** The pending approval to decide with [ExecutionStore.decideApproval]. */
        public val approval: ApprovalRecord,
    ) : ApprovalCall()

    /**
     * The write began, and nobody can say yet whether it took effect. Do not report it as refused or failed, and do not make
     * it again under another key: ask the other system by the key of [unknown] and record what it says for [step] with
     * `reconcileCompleted` or `reconcileFailed`. Until then a later call of the step throws [ExecutionConflictException],
     * whose [ExecutionConflictException.unknown] says the same; after it the call is [Done].
     */
    public class Unknown(
        /** The step to settle. */
        public val step: StepKey,
        /** Why it is not known, since when, the key, and the sentence for a model. */
        public val unknown: WriteOutcome.Unknown,
    ) : ApprovalCall()
}
