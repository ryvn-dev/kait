@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The runs above a child run: its parent [runId] in [store], and the runs [above] that one. The child asks its model,
 * enters a tool handler and saves its state only while this worker still holds the lease of each of them, so a worker
 * that lost the root cannot settle the child even while it still holds the child's own lease.
 */
internal class ChildAncestry(
    private val store: RunLeases,
    private val runId: String,
    private val above: ChildAncestry?,
) : AbstractCoroutineContextElement(Key) {
    /** Throws [ExecutionConflictException] (KAIT-E126, `StaleVersion`) unless every run above holds a live lease, root first. */
    suspend fun check() {
        above?.check()
        store.checkRunLease(runId)
    }

    companion object Key : CoroutineContext.Key<ChildAncestry>
}

/**
 * What the child run of one call spends, counted against its parent's run [parent] and every run above it as the child
 * spends it, so the provider attempts and [budgets] of each hold over the whole tree. [charged] is what the parent
 * counted before; a count only adds what is new, so a child that is resumed or read back is never counted twice.
 */
internal class ChildTally(
    private val parent: LoopRun,
    private val maxProviderAttempts: Int,
    private val budgets: List<BudgetMiddleware<*>>,
    charged: ChildCharge,
) {
    /** The token limits over every run that the parent and the runs above it count toward. */
    val storedBudgets: List<StoredBudget> get() = parent.storedBudgets

    /** What of the child the parent counted so far; the parent saves it with its own counts. */
    @Volatile
    var charged: ChildCharge = charged
        private set

    /** Counts what [seen], the child's counts so far, adds to [charged], against the parent and the runs above it. */
    fun count(seen: ChildCharge) {
        synchronized(this) {
            val added = charged.upTo(seen)
            charged = charged.atLeast(seen)
            parent.providerAttempts.addAndGet(added.attempts)
            parent.tokens.updateAndGet { it + TokenTotals(added.inputTokens, added.outputTokens) }
        }
        parent.above?.count(parent.spent)
    }

    /** Throws the limit a run above the child reached, root first, as that run would on its own next model call. */
    fun check() {
        parent.above?.check()
        if (parent.providerAttempts.get() > maxProviderAttempts) {
            throw LimitExceededException(
                "Run '${parent.countedRunId}', which handed work to a child agent, reached its limit of " +
                    "$maxProviderAttempts provider attempts (maxProviderAttempts, child runs and retries included), so the " +
                    "child's model was not asked again. Find out what used them: retries of a failing provider, or a parent " +
                    "or child that keeps asking for tools. Raise maxProviderAttempts in createAgent { } of the agent that " +
                    "delegates only when the task needs more.",
            )
        }
        for (budget in budgets) budget.check(parent.tokens.get())
    }

    /** [response] to [sent] with the usage a budget above the child counts when the provider reported none. */
    fun estimated(response: ModelResponse, sent: List<Message>): ModelResponse =
        budgets.firstOrNull()?.estimated(response, sent) ?: parent.above?.estimated(response, sent) ?: response
}

private const val STAYS_OPEN =
    "The turn stays open, and a resume reads the same: check what was done, then end its root run with finishRun."

/** How a delegation came out, carried beside the pipeline's result so no middleware can turn it into another. */
private sealed interface ChildEnd {
    /** The child run finished, completed or failed for good, with [receipt]. */
    class Returned(val receipt: ChildReceipt) : ChildEnd

    /** The child run waits for a person on [approvals]. */
    class Paused(val approvals: List<PendingApproval>) : ChildEnd

    /** The child run stopped with [error] and keeps its state for a resume; so does its parent. */
    class Kept(val error: Throwable) : ChildEnd

    /** The child run, or the parent it finished for, was asked to stop: the parent stops at this call. */
    object Stopped : ChildEnd
}

/**
 * The child agent calls of a turn: a model step that calls one of [children] runs that call alone, as a child run in
 * [store] under its own run lease, below the run lease of every run above it. The child's id comes from the call's
 * place, so a resumed parent finds the same child: a child that finished is only read back, one that stopped is
 * resumed, and a write it recorded never runs again. [pipeline] gates the call as any tool call of the parent, and what
 * the child spends counts against the parent's [maxProviderAttempts] and [budgets].
 */
internal class ChildCalls<C>(
    private val children: Map<String, LoopAgent<C>>,
    private val store: RunLeases,
    private val pipeline: ToolPipeline<C>,
    private val failures: ToolFailureMode,
    private val maxProviderAttempts: Int,
    private val budgets: List<BudgetMiddleware<*>>,
) {
    /** True when [name] is the tool of a child agent. */
    fun delegates(name: String): Boolean = name in children

    /**
     * Runs the calls of model step [step] of [turn], one of which delegates: a step of more than one call runs none of
     * them and answers each with a refusal (KAIT-E135); a sole call runs its child, then saves its result in the turn
     * before the turn goes on, or saves the turn waiting with the child's approvals under aliases and returns null.
     * [link] is the delegation the turn was linked to before it stopped, [known] the results it already has. A turn that was
     * asked to stop, or whose child was, throws [DurableRunState.stopRefusal] before it goes on.
     */
    suspend fun execute(
        turn: TurnSession,
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visible: Set<String>?,
        step: Int,
        known: Map<Int, ToolResult>,
        link: ParentLink?,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint.Tools,
    ): List<ToolResult>? {
        if (calls.size > 1) {
            val names = calls.map { it.name }.filter(::delegates).distinct().joinToString(", ") { "'$it'" }
            val refusal = "KAIT-E135: $names hands work to another agent and must be the only tool call of its step, so " +
                "none of the ${calls.size} calls of this step ran. Call $names again on its own, and the other tools " +
                "in a later step."
            return calls.mapIndexed { index, call ->
                known[index]?.withToolCallId(call.id)
                    ?: pipeline.refuse(call, operationIdFor(turn.durable.runId, step, index), CallPosition(step, index), refusal, emit)
            }
        }
        val call = calls.single()
        val at = CallPosition(step, 0)
        val run = currentCoroutineContext()[KaitRun] as? LoopRun ?: throw IllegalStateException("A child agent call runs in a turn's run.")
        turn.delegated = null
        if (turn.outdated) turn.touch { checkpoint(known, emptyMap()).withLink(link) }
        known[0]?.let { result ->
            // The turn stopped after it saved the result: what its record still misses of the call is added first.
            link?.let {
                if (it.returned) recordWrites(turn, step, it, writesReturned(it))
                recordEnd(turn, step, it, result.outcome, run.calls[at])
                if (!it.returned) giveUp(turn, it, code = null)
            }
            return listOf(result.withToolCallId(call.id))
        }
        val parentId = turn.durable.runId
        val ended = AtomicReference<ChildEnd?>(null)
        val ids = link?.ids ?: CallIds()
        // The turn may have stopped after it created the child and before it saved that it did. A child that is gone is
        // refused where it is resumed.
        val stopped = link?.let { turn.durable.store.loadRun(it.childId) }
        val authorized = link != null && (stopped?.let { !turn.durable.store.hasUnstartedWork(it) } ?: link.created)
        var current = link
        val tally = ChildTally(run, maxProviderAttempts, budgets, link?.charged ?: ChildCharge.NONE)
        turn.stopsAt = { checkpoint(emptyMap(), emptyMap()).withLink(current?.withCharged(tally.charged)) }
        turn.durable.requireNoStop()
        // A call that threw has its end in the record alone until its turn is finished: that end stands. It is recorded
        // only once no child is open, so an open one spares reading the record.
        if (link != null && (stopped == null || stopped.run.status == RunStatus.Finished)) {
            turn.durable.recorder?.endOf(link.ids)?.let { ended ->
                val kept = delegatedCall(call, at, parentId, ended, handlerEnded(ended), AnsweredBy.Handler)
                run.calls.settled(kept)
                val result = resultOfEnded(turn, step, call, link, stopped, ended, tally, emit, checkpoint)
                run.calls.settled(kept.withEnd(ToolEnd(result)))
                return listOf(result)
            }
        }
        fun unfinished(writes: List<ChildWrite>): String =
            "The task was given before and is not finished. ${whatWasWritten(call.name, writes)}"
        // How the call ends while its child runs: a middleware may leave the child running, whose end then comes too late.
        val running = ChildEnd.Kept(stillRunning(call, parentId, step))
        /** How the child ended, decided once its call has. */
        fun settledEnd(): ChildEnd? = ended.updateAndGet { if (it === running) ChildEnd.Kept(running.error) else it }
        /** Saves [result] in the turn, linked to [to]; the turn goes on from there. */
        suspend fun save(result: ToolResult, to: ParentLink) {
            val answered = checkpoint(mapOf(0 to result), emptyMap()).withLink(to)
            turn.save(answered, RunStatus.Running)
            turn.delegated = answered
        }
        /** Keeps the end [settled] gives a call whose child returned [receipt]; null when the turn reads the child again. */
        suspend fun returned(receipt: ChildReceipt, settled: Settlement): Settlement? {
            val linked = current ?: throw IllegalStateException("A returned child call has its link.")
            val failure = settled.failure
            if (failure != null && keepsTurn(failure)) {
                recordQuietly(turn, step, linked, writesToTell(receipt), failure)
                return null
            }
            val to = linked.withCharged(tally.charged).withReturned()
            val kept = delegatedCall(call, at, parentId, settled.outcome, settled.handler, AnsweredBy.Handler)
                .withEnd(ToolEnd(settled.result(call.id)).takeIf { failure == null })
            run.calls.settled(kept)
            if (failure == null) save(settled.result(call.id), to)
            return recorded(settled) {
                recordWrites(turn, step, to, writesToTell(receipt))
                recordEnd(turn, step, to, settled.outcome, kept)
            }
        }
        /**
         * Keeps the end [settled] gives a call that a resume made again and the gate or a middleware ended without its
         * child: what the child of [before] wrote stands, whatever the call is told now.
         */
        suspend fun ended(before: ParentLink, settled: Settlement): Settlement? {
            val failure = settled.failure
            if (failure != null && (isFatal(failure) || keepsTurn(failure))) return null
            // Every middleware is told of a call that writes, as each one to a child agent does.
            val answered = if (failure == null && Reader.Listener in settled.hears) AnsweredBy.Middleware else AnsweredBy.Nobody
            fun kept(outcome: ToolCallOutcome, end: ToolEnd? = null) =
                delegatedCall(call, at, parentId, outcome, HandlerEnd.StillRunning, answered).withEnd(end).also(run.calls::settled)
            try {
                val wrote = writesBelow(turn, step, before)
                if (failure == null) {
                    val told = if (wrote.isEmpty()) settled else settled.unknown("${settled.text} ${unfinished(wrote)}")
                    val kept = kept(told.outcome, ToolEnd(told.result(call.id)))
                    save(told.result(call.id), before)
                    return recorded(told) {
                        recordEnd(turn, step, before, told.outcome, kept)
                        giveUp(turn, before, code = null)
                    }
                }
                if (wrote.isNotEmpty()) {
                    val text = "${failure.message} ${unfinished(wrote)} $STAYS_OPEN"
                    throw UnknownToolOutcomeException(call.name, settled.operationId, text, failure)
                }
                // Until its child is finished a later resume may still run it, so the call has not ended before that.
                giveUp(turn, before, recordCode(failure))
                recordEnd(turn, step, before, settled.outcome, kept(settled.outcome))
                return settled
            } catch (open: Exception) {
                if (failure != null && open.cause !== failure) open.addSuppressed(failure)
                throw open
            }
        }
        val invocation = ToolInvocation.loop(
            call, context, operationIdFor(parentId, step, 0), at, failures, visible, emit,
            ToolDispatch.Child(
                ids, resumed = link != null, authorized,
                keep = { settled ->
                    val end = settledEnd()
                    // The turn stays open over a child that did not finish.
                    turn.childOpen = end is ChildEnd.Kept || end is ChildEnd.Paused || end is ChildEnd.Stopped
                    when (end) {
                        is ChildEnd.Kept, is ChildEnd.Paused, is ChildEnd.Stopped -> null
                        is ChildEnd.Returned -> returned(end.receipt, settled)
                        null -> if (link == null) settled else ended(link, settled)
                    }
                },
            ) { request ->
                ended.set(running)
                run.calls.handedOver(ChildCall(at, childRunId(parentId, step, 0)))
                run.calls.noted(
                    delegatedCall(call, at, parentId, ToolCallOutcome.Unknown, HandlerEnd.StillRunning, AnsweredBy.Handler),
                )
                val end = try {
                    delegate(turn, call, context, step, current, ids, tally, { current = it }, checkpoint)
                } catch (e: Throwable) {
                    ended.compareAndSet(running, ChildEnd.Kept(e))
                    if (!isFatal(e)) current?.let { recordOpenWrites(turn, step, it, e) }
                    throw e
                }
                ended.compareAndSet(running, end)
                when (end) {
                    is ChildEnd.Returned -> resultOf(parentId, step, call, end.receipt)
                    is ChildEnd.Paused -> ToolResult(call.id, "Waiting for a person's approval.")
                    is ChildEnd.Stopped -> ToolResult(call.id, "The run was asked to stop.")
                    is ChildEnd.Kept -> throw end.error
                }
            },
        )
        val result = try {
            pipeline.execute(invocation)
        } catch (e: Throwable) {
            val end = settledEnd()
            throw if (end is ChildEnd.Kept && !isFatal(e)) stopOf(call, end.error, e) else e
        }
        return when (val end = settledEnd()) {
            // The gate refused the call, or a middleware answered it: this pass entered no child.
            null -> {
                if (link == null) turn.delegated = checkpoint(mapOf(0 to result), emptyMap()).withLink(null)
                listOf(result)
            }
            is ChildEnd.Kept -> throw stopOf(call, end.error, null)
            is ChildEnd.Stopped -> throw turn.durable.stopRefusal()
            is ChildEnd.Paused -> {
                val linked = current ?: throw IllegalStateException("A paused child call has its link.")
                val aliases = linked.aliases.toMutableMap()
                val aliasOf = linked.aliases.entries.associate { (alias, approvalId) -> approvalId to alias }
                val approvals = end.approvals.map { approval ->
                    val alias = aliasOf[approval.approvalId] ?: UUID.randomUUID().toString().also { aliases[it] = approval.approvalId }
                    approval.withApprovalId(alias)
                }
                val waiting = linked.withAliases(aliases).withCharged(tally.charged)
                current = waiting
                turn.save(checkpoint(emptyMap(), emptyMap()).withLink(waiting), RunStatus.Waiting)
                turn.paused = approvals
                null
            }
            is ChildEnd.Returned -> listOf(result)
        }
    }

    /**
     * The result of [call], which the record of [turn] says ended with [ended] though the turn holds no result of it: the
     * call threw, and the turn stopped before it was finished. Nothing is asked or run again. [child] is the finished run
     * of [link], null when there is none.
     */
    private suspend fun resultOfEnded(
        turn: TurnSession,
        step: Int,
        call: ToolCall,
        link: ParentLink,
        child: StoredRun?,
        ended: ToolCallOutcome,
        tally: ChildTally,
        emit: (suspend (AgentEvent) -> Unit)?,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint.Tools,
    ): ToolResult {
        val receipt = child?.let { receiptIn(link, it) } ?: ChildReceipt(completed = false, "", null, ChildCharge.NONE)
        tally.count(receipt.charge)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        val result = try {
            resultOf(turn.durable.runId, step, call, receipt, ended)
        } catch (e: KaitException) {
            emit?.let { pipeline.sendFinished(it, AgentEvent.ToolFinished(call.id, call.name, "Error: ${e.message}", isError = true, outcome = ended), e) }
            throw e
        }
        val answered = checkpoint(mapOf(0 to result), emptyMap()).withLink(link.withCharged(tally.charged))
        turn.save(answered, RunStatus.Running)
        turn.delegated = answered
        emit?.invoke(AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome))
        return result
    }

    /** How the handler of a call ended whose record says that it ended with [outcome] once it was handed over. */
    private fun handlerEnded(outcome: ToolCallOutcome): HandlerEnd = when (outcome) {
        ToolCallOutcome.Completed -> HandlerEnd.Returned
        ToolCallOutcome.Failed -> HandlerEnd.FailedNothingDone
        ToolCallOutcome.Rejected -> HandlerEnd.Refused
        ToolCallOutcome.Cancelled -> HandlerEnd.Cancelled
        ToolCallOutcome.Unknown -> HandlerEnd.OutcomeUnknown
    }

    /** [settled] once [record] recorded it in the parent's record; a record that does not take it stops the turn. */
    private suspend fun recorded(settled: Settlement, record: suspend () -> Unit): Settlement =
        try {
            record()
            settled
        } catch (e: Exception) {
            settled.failure?.addSuppressed(e)
            settled.failed(e)
        }

    /** What the caller gets when a middleware ended the call of a child that was still running. */
    private fun stillRunning(call: ToolCall, parentId: String, step: Int) = UnknownToolOutcomeException(
        call.name, operationIdFor(parentId, step, 0),
        "Agent '${call.name}' was still running when a middleware ended its call, so what it did is not known. Its run keeps " +
            "its state: resume this run to continue it.",
    )

    /**
     * What stops a turn whose child stopped with [error] and stays open, when the call threw [thrown] or a middleware
     * answered it: [error], as the child threw it. A middleware's own time limit around the call cancels the child
     * without cancelling the run, so there the run stops with what the middleware threw, or says so itself.
     */
    private suspend fun stopOf(call: ToolCall, error: Throwable, thrown: Throwable?): Throwable {
        if (error is CancellationException && currentCoroutineContext().isActive) {
            return thrown?.takeIf { it !is CancellationException } ?: ToolException(
                call.name,
                "Agent '${call.name}' was cancelled around its call while the run was still active, by a time limit of a " +
                    "middleware, say. Its run keeps its state: resume this run to continue it.",
                error,
            )
        }
        if (thrown != null && thrown !== error) error.addSuppressed(thrown)
        return error
    }

    /**
     * How a delegation that returned [receipt] ended. A child that failed after a write of it took effect did part of
     * its task, and one that left a write without a known outcome may have, so the call's outcome is unknown then.
     */
    private fun outcomeOf(receipt: ChildReceipt): ToolCallOutcome {
        val writes = receipt.writes.orEmpty()
        return when {
            writes.any { it.outcome == ToolCallOutcome.Unknown } -> ToolCallOutcome.Unknown
            receipt.completed -> ToolCallOutcome.Completed
            writes.isNotEmpty() -> ToolCallOutcome.Unknown
            else -> ToolCallOutcome.Failed
        }
    }

    /**
     * The parent's result of [call], call 0 of model step [step] of run [parentId], from [receipt]: the child's answer,
     * or its failure's code, with the names of the write tools that took effect or may have. [outcome] is what the
     * receipt says, unless the call ended otherwise, as one that was refused did.
     */
    private fun resultOf(
        parentId: String,
        step: Int,
        call: ToolCall,
        receipt: ChildReceipt,
        outcome: ToolCallOutcome = outcomeOf(receipt),
    ): ToolResult {
        if (outcome == ToolCallOutcome.Completed) {
            if (receipt.files.isEmpty()) return ToolResult(call.id, receipt.text)
            // A child's answer is not fitted to the output limit, so the line for each of its files is added here.
            val text = receipt.text + "\n\n" + receipt.files.joinToString("\n", transform = ::fileLine)
            return ToolResult(call.id, text).run { withContent(content.withParts(receipt.files)) }
        }
        if (outcome == ToolCallOutcome.Rejected) {
            val refused = "the call was refused before this turn was resumed, and nothing more of it will run"
            if (failures == ToolFailureMode.Throw) throw ToolDeniedException(call.name, refused)
            return ToolResult(call.id, "Error: tool call denied: $refused", isError = true).withOutcome(outcome)
        }
        val failed = "Agent '${call.name}' could not finish the task (${receipt.code ?: "OTHER"})"
        val text = when {
            outcome == ToolCallOutcome.Failed -> "$failed; nothing more of it will run."
            receipt.completed -> "Agent '${call.name}' answered: ${receipt.text}\n${whatWasWritten(call.name, receipt.writes.orEmpty())}"
            else -> "$failed. ${whatWasWritten(call.name, receipt.writes.orEmpty())}"
        }
        if (failures == ToolFailureMode.Throw) {
            if (outcome == ToolCallOutcome.Failed) throw ToolException(call.name, text)
            throw UnknownToolOutcomeException(
                call.name, operationIdFor(parentId, step, 0),
                "$text $STAYS_OPEN",
            )
        }
        return ToolResult(call.id, "Error: $text", isError = true).withOutcome(outcome)
    }

    /** What the parent's model reads of the [writes] behind an unfinished task it gave agent [name]: names of tools alone. */
    private fun whatWasWritten(name: String, writes: List<ChildWrite>): String {
        fun tools(outcome: ToolCallOutcome) =
            writes.filter { it.outcome == outcome }.map { "'${it.tool}'" }.distinct().joinToString(", ").ifEmpty { null }
        return listOfNotNull(
            tools(ToolCallOutcome.Completed)?.let { "Of its write tools, these took effect: $it." },
            tools(ToolCallOutcome.Unknown)?.let { "No result was recorded for these write tools, which may have taken effect: $it." },
            "The outcome of the task as a whole is unknown. Do not give '$name' this task again: that would be new work, " +
                "which can repeat those writes. Check what was done first.",
        ).joinToString(" ")
    }

    /**
     * The writes that took effect under the child of [link], a call the resumed [turn] made again without reaching the
     * child. While one of them has no known outcome the turn does not go on over it: it stays open, with KAIT-E126
     * naming the run and the step (`StepRunning`, or `StepOutcomeUnknown` to reconcile), as when the child is resumed.
     */
    private suspend fun writesBelow(turn: TurnSession, step: Int, link: ParentLink): List<ChildWrite> {
        // Set until the writes were read, so a store that fails here keeps the turn too.
        turn.childOpen = true
        val writes = store.loadRun(link.childId)?.let { writesUnder(children.getValue(link.name), it) }.orEmpty()
        recordWrites(turn, step, link, writes)
        writes.firstOrNull { it.outcome == ToolCallOutcome.Unknown }?.let { open ->
            val written = StepKey(open.step, 0)
            val record = store.loadRun(open.runId)?.startedToolRecord(written) as? StepRecord.Started
            throw record?.let { startedConflict(store, open.runId, it) }
                ?: ExecutionConflictException(open.runId, ExecutionConflictReason.StepOutcomeUnknown, step = written)
        }
        turn.childOpen = false
        return writes.filter { it.outcome == ToolCallOutcome.Completed }
    }

    /**
     * Finishes the child run of [link], and every run below it, whose call [turn] ended without entering it: nothing
     * resumes them any more, and the approvals they asked for go with them. One that cannot be finished keeps the turn
     * open, and its next resume finishes it. [code] is what the call failed with, null when it was answered.
     */
    suspend fun giveUp(turn: TurnSession, link: ParentLink, code: String?) {
        turn.childOpen = true
        finishBelow(turn.durable.runId, link.childId, code)
        turn.childOpen = false
    }

    /** Finishes open run [childId] below [parentId] with a receipt, the runs below it first: once finished it names none. */
    private suspend fun finishBelow(parentId: String, childId: String, code: String?) {
        if (store.loadRun(childId).let { it == null || it.run.status == RunStatus.Finished }) return
        val ancestry = ChildAncestry(store, parentId, currentCoroutineContext()[ChildAncestry])
        withContext(ancestry) {
            store.withRunLease(childId) {
                val open = store.loadRun(childId)?.takeIf { it.run.status != RunStatus.Finished } ?: return@withRunLease
                val state = open.run.state
                open.outcomeUnknown.firstOrNull()?.let { throw startedConflict(store, childId, it) }
                TurnCheckpoint.childOf(state)?.let { finishBelow(childId, it, code) }
                val last = TurnCheckpoint.abandoned(open, by = null, store.receiptOfAbandoned(open, code), store.stopSeen(childId, state))
                ancestry.check()
                store.saveRun(childId, RunStatus.Finished, last, open.run.version)
            }
        }
    }

    /**
     * Runs or reads back the child of [call], call 0 of model step [step] of [turn]: links the turn to the child before
     * creating it, creates it once, resumes it when it stopped, and reads a finished one's receipt without running it.
     * The run's record shows the call under [ids], and [tally] counts what the child spends. [onLink] gets each link
     * saved, which the caller saves again with the step's end.
     */
    private suspend fun delegate(
        turn: TurnSession,
        call: ToolCall,
        context: C,
        step: Int,
        link: ParentLink?,
        ids: CallIds,
        tally: ChildTally,
        onLink: (ParentLink) -> Unit,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint.Tools,
    ): ChildEnd {
        val child = children.getValue(call.name)
        val parentId = turn.durable.runId
        val message = childMessage(call.arguments)
            ?: throw IllegalStateException("A child agent call reaches its child only with the message its gate checked.")
        val depth = (turn.lineage.child?.depth ?: 0) + 1
        val binding = childBinding(call.name, message, child.declaredTools, turn.owner)
        val childId = childRunId(parentId, step, 0)
        val expected = ChildLink(parentId, step, 0, call.name, binding, depth)
        if (link != null && (link.index != 0 || link.name != call.name || link.binding != binding || link.childId != childId)) {
            throw changedSetup(
                parentId,
                "its call to child agent '${call.name}' is not the one the child run was linked to: the message, the " +
                    "child agent's tools or the owner changed",
            )
        }
        val ancestry = ChildAncestry(store, parentId, currentCoroutineContext()[ChildAncestry])
        ancestry.check()
        var current = link ?: ParentLink(0, call.name, binding, childId, ids)
        suspend fun save(next: ParentLink) {
            current = next
            turn.save(checkpoint(emptyMap(), emptyMap()).withLink(next), RunStatus.Running)
            onLink(next)
        }
        /** Marks the child created, in the turn first and then in its record; again on a resume, in case it stopped between. */
        suspend fun linked() {
            if (!current.created) save(current.withCreated(recordIdOf(childId)))
            record(turn, "child.linked", step, current)
        }
        /**
         * The end of a child that finished as [finished] holds it, with everything it spent counted. One that a request to
         * stop finished ends this turn as well when it was asked too.
         */
        suspend fun returned(finished: StoredRun): ChildEnd {
            val receipt = withWrites(receiptOf(parentId, childId, finished, expected), finished, child)
            tally.count(receipt.charge)
            if (stopIdIn(finished.run.state) != null && turn.durable.stopAsked() != null) return ChildEnd.Stopped
            return ChildEnd.Returned(receipt)
        }
        if (link == null) save(current) else onLink(current)
        if (current.created) linked()
        // A finished child is only read: the lease of a finished run is refused, and its receipt is what it returned.
        store.loadRun(childId)?.takeIf { it.run.status == RunStatus.Finished }?.let { return returned(it) }
        return withContext(ancestry) {
            store.withRunLease(childId) {
                val stored = store.loadRun(childId)
                val session = when {
                    stored == null -> {
                        // A child created once and gone since is never created again: its recorded writes went with it.
                        if (current.created) throw ExecutionConflictException(childId, ExecutionConflictReason.RunNotFound)
                        child.openChild(store, childId, message, turn.owner, TurnLineage(leased = true, expected)).also { linked() }
                    }
                    stored.run.status == RunStatus.Finished -> return@withRunLease returned(stored)
                    else -> {
                        // What was reconciled since the turn stopped is recorded before anything goes on after it.
                        recordWrites(turn, step, current, writesUnder(child, stored).filter { it.outcome != ToolCallOutcome.Unknown })
                        child.reopenChild(store, parentId, childId, stored, expected, turn.owner, context).also {
                            if (!current.created) linked()
                        }
                    }
                }
                // A child that only gives its receipt, or is given up, leaves the turn at rest.
                turn.touch { checkpoint(emptyMap(), emptyMap()).withLink(current) }
                session.above = tally
                session.childEvents = turn.childEvents
                val ran = try {
                    child.runChild(session, message, context)
                } catch (e: Throwable) {
                    if (isFatal(e) || keepsTurn(e)) throw e
                    // A failure for good finished the child with its receipt, which the parent reads below.
                    val finished = store.loadRun(childId)?.takeIf { it.run.status == RunStatus.Finished } ?: throw e
                    return@withRunLease returned(finished)
                }
                val rests = session.stopped?.takeIf { it.resumable }
                if (rests != null || session.paused != null && session.stopped == null) {
                    tally.count(ChildCharge(ran.providerAttempts, ran.usage.inputTokens.toLong(), ran.usage.outputTokens.toLong()))
                    if (rests == null) return@withRunLease ChildEnd.Paused(session.paused.orEmpty())
                    if (turn.durable.stopAsked() == null) turn.stoppedBelow = rests
                    return@withRunLease ChildEnd.Stopped
                }
                val finished = store.loadRun(childId)?.takeIf { it.run.status == RunStatus.Finished }
                    ?: throw IllegalStateException("Child run of agent '${call.name}' returned without finishing.")
                returned(finished)
            }
        }
    }

    /** The receipt of finished child [childId]; KAIT-E221 when the child was linked to another call, KAIT-E138 when it has none. */
    private fun receiptOf(parentId: String, childId: String, stored: StoredRun, expected: ChildLink): ChildReceipt {
        val (link, receipt) = TurnCheckpoint.finishedChild(childId, stored.run.state)
            ?: throw TurnCheckpoint.unreadable(childId, "it finished without the receipt a child run keeps for its parent")
        if (!link.sameAs(expected)) {
            throw changedSetup(parentId, "child run of agent '${expected.name}' was linked to another call or agent setup")
        }
        return receipt
    }

    /** [receipt] of the [finished] run of [child] with its writes, which one saved before receipts held them reads from the run. */
    private suspend fun withWrites(receipt: ChildReceipt, finished: StoredRun, child: LoopAgent<C>): ChildReceipt {
        // The files the child's tools kept are under the child's run; the parent's result names them from there.
        val files = namedFiles(finished)
        val writes = receipt.writes ?: store.writesOf(finished, child.lastDelegatingStep).filter { it.mayHaveTakenEffect }
        return ChildReceipt(receipt.completed, receipt.text, receipt.code, receipt.charge, writes, files)
    }

    /** The [writesToTell] of the child of [link], which returned the result the turn holds. */
    private suspend fun writesReturned(link: ParentLink): List<ChildWrite> {
        val finished = store.loadRun(link.childId)?.takeIf { it.run.status == RunStatus.Finished } ?: return emptyList()
        return receiptIn(link, finished)?.let(::writesToTell).orEmpty()
    }

    /** The receipt [finished], the child run of [link], keeps, with its writes; null when it keeps none. */
    private suspend fun receiptIn(link: ParentLink, finished: StoredRun): ChildReceipt? =
        TurnCheckpoint.finishedChild(link.childId, finished.run.state)
            ?.let { (_, receipt) -> withWrites(receipt, finished, children.getValue(link.name)) }

    /** The writes of open child run [stored] of agent [child] and of the runs below it. */
    private suspend fun writesUnder(child: LoopAgent<C>, stored: StoredRun): List<ChildWrite> =
        store.writesOf(stored, if (child.lastDelegatingStep < 0) -1 else TurnCheckpoint.stepOf(stored.run.state))

    /** The writes of [receipt] the parent's record names: all of a child that failed, and any without a known outcome. */
    private fun writesToTell(receipt: ChildReceipt): List<ChildWrite> =
        receipt.writes.orEmpty().filter { !receipt.completed || it.outcome == ToolCallOutcome.Unknown }

    /** The `child.write` event of [write], under the call of [link]: its fields and the id it is recorded once under. */
    private fun eventOf(link: ParentLink, recordId: String, write: ChildWrite): Pair<List<Pair<String, Any?>>, String> =
        listOf(
            "childRecordId" to recordId, "childRun" to write.runId, "tool" to write.tool, "childStep" to write.step,
            "outcome" to write.outcome.name,
        ) to link.ids.eventId("child.write:${write.runId}:${write.step}:${write.outcome}")

    /**
     * Records each of [writes], under the child of [link], in the parent's record with the run, tool and step that find
     * it: Unknown while it has to be reconciled in that run, then what it came to. Each is recorded once.
     */
    private suspend fun recordWrites(turn: TurnSession, step: Int, link: ParentLink, writes: List<ChildWrite>) {
        val recorder = turn.durable.recorder ?: return
        for (write in writes) {
            val (fields, eventId) = eventOf(link, link.recordId ?: return, write)
            recorder.append("child.write", fields, sourceOf(turn, step), eventId)
        }
    }

    /** [recordWrites] on the way of failure [failure], whose place no failure to record takes. */
    private suspend fun recordQuietly(turn: TurnSession, step: Int, link: ParentLink, writes: List<ChildWrite>, failure: Throwable) {
        val recorder = turn.durable.recorder ?: return
        for (write in writes) {
            val (fields, eventId) = eventOf(link, link.recordId ?: return, write)
            if (!recorder.appendQuietly(failure, "child.write", fields, sourceOf(turn, step), eventId)) return
        }
    }

    /** Records the writes without a known outcome that the child of [link] stopped with, as it stopped with [failure]. */
    private suspend fun recordOpenWrites(turn: TurnSession, step: Int, link: ParentLink, failure: Throwable) {
        if (turn.durable.recorder == null || !link.created) return
        val open = try {
            withContext(NonCancellable) {
                withTimeoutOrNull(QUIET_BOUND) { store.loadRun(link.childId)?.let { writesUnder(children.getValue(link.name), it) } }
            }
        } catch (unread: Throwable) {
            if (isFatal(unread)) throw unread
            if (unread !== failure) failure.addSuppressed(unread)
            return
        }
        recordQuietly(turn, step, link, open.orEmpty().filter { it.outcome == ToolCallOutcome.Unknown }, failure)
    }

    /**
     * Records [kind] in the parent's record: the call's operation and the child's record id;
     * once per call, however often a resume repeats it.
     */
    private suspend fun record(turn: TurnSession, kind: String, step: Int, link: ParentLink) {
        val recorder = turn.durable.recorder ?: return
        recorder.append(kind, listOf("childRecordId" to (link.recordId ?: return)), sourceOf(turn, step), link.ids.eventId(kind))
    }

    /** The id of child run [childId]'s own record; null when the store keeps none. */
    private suspend fun recordIdOf(childId: String): String? =
        ((store as? RunRecords)?.runRecord(childId)?.get("recordId") as? JsonPrimitive)?.content

    /**
     * Records that the call of [link] ended with [outcome], and first that its child returned when it did; once each. [kept]
     * is what the turn keeps of the end, null in a turn of an earlier format, which does not say that a middleware gave it.
     */
    private suspend fun recordEnd(turn: TurnSession, step: Int, link: ParentLink, outcome: ToolCallOutcome, kept: SettledCall?) {
        if (link.returned) record(turn, "child.returned", step, link)
        val substituted = kept?.answered == AnsweredBy.Middleware && outcome != ToolCallOutcome.Unknown
        turn.durable.recorder?.let { ToolTrace(it, sourceOf(turn, step), write = false, link.ids).ended(outcome, substituted) }
    }

    /** The private key the parent's record maps to the operation alias of the call of model step [step]. */
    private fun sourceOf(turn: TurnSession, step: Int): String = "call:" + operationIdFor(turn.durable.runId, step, 0)
}
