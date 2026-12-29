@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.AnswerRejectedException
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRefusalException
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.StructuredCheck
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredOutputException
import dev.ryvn.kait.StructuredOutputFailure
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/**
 * The agent loop over one conversation: [run] bounds, locks and scopes a run, and its loop asks the model, runs the
 * tool calls the model asks for (through [toolBatch], or [turnTools] in a turn that can pause), repairs structured
 * output, and ends with the afterAgent hooks of [middleware]. A turn that was asked to stop ends before its next model
 * attempt or call instead.
 */
internal class RunLoop<C>(
    spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
    private val toolSpecs: List<ToolSpec>,
    private val toolsByName: Map<String, Tool>,
    private val toolPipeline: ToolPipeline<C>,
    private val toolBatch: ToolBatch<C>,
    private val turnTools: TurnTools<C>,
    private val modelCaller: ModelCaller<C>,
    private val failedRun: (Throwable, List<RunToolCall>, Boolean) -> Throwable,
    private val childNames: Set<String> = emptySet(),
    private val runEnded: (runId: String) -> Unit = {},
) {
    private val model: ChatModel = spec.model
    private val checkpointer: Checkpointer? = spec.checkpointer
    private val executionStore: ExecutionStore? = spec.executionStore
    private val maxSteps: Int = spec.maxSteps
    private val timeout: Duration? = spec.timeout
    private val temperature: Double? = spec.temperature
    private val structuredRepairAttempts: Int = spec.structuredRepairAttempts
    private val maxReasks: Int = spec.maxReasks
    private val streamOnlyAcceptedText: Boolean = spec.streamOnlyAcceptedText
    private val cleanupTimeout: Duration? = spec.cleanupTimeout
    private val threadLocks = ThreadLocks()
    private val limitNames = limitNamesByCounter(middleware)

    /** The tool that reads on in a cut output, once one of the run's [calls] had its output cut. */
    private fun reading(calls: RunCalls): ToolSpec? = toolPipeline.readingTool?.spec?.takeIf { calls.holdCut() }

    suspend fun <T> invokeStructuredOutput(
        input: RunInput,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
        runId: String? = null,
    ): StructuredResult<T> {
        var decoded: T? = null
        var decodeError: Throwable? = null
        var lastField: String? = null
        var lastRawReply: String? = null
        val structured = StructuredSpec(
            schema = output.schema,
            schemaName = output.schemaName,
            typeName = output.typeName,
            validate = { text ->
                when (val check = output.check(text)) {
                    is StructuredCheck.Accepted -> {
                        decoded = check.value
                        null
                    }
                    is StructuredCheck.Rejected -> {
                        lastRawReply = check.rawReply
                        if (check.cause != null) {
                            decodeError = check.cause
                            lastField = check.field
                        }
                        StructuredValidation(
                            check.error,
                            check.kind,
                            field = check.field,
                            rawReply = check.rawReply,
                        )
                    }
                }
            },
        )
        val result = run(input, conversationId, context, structured, emit = null, runIdOverride = runId)
        val value = decoded ?: throw StructuredOutputException(
            StructuredOutputFailure.Parse,
            "Structured output did not decode as ${output.typeName}. " +
                "Inspect exception.kind and cause, simplify the type, or raise " +
                "structuredRepairAttempts.",
            decodeError,
            field = lastField,
            rawReply = lastRawReply,
        )
        return StructuredResult<T>(value, result.usage).withRunId(result.runId)
    }

    /** KAIT-E149 when the calling code runs inside a run of this agent that holds [conversationId]. */
    suspend fun requireNotHeld(conversationId: String?) {
        if (conversationId != null && checkpointer != null) threadLocks.requireNotHeld(conversationId)
    }

    /** KAIT-E210 when [conversationId] names a conversation and there is nothing to keep it in. */
    fun requireHistory(conversationId: String?) {
        if (conversationId != null && checkpointer == null) {
            throw KaitConfigurationException(
                "KAIT-E210",
                "conversationId '$conversationId' was passed but no checkpointer " +
                    "is configured, so history would silently be lost. Set " +
                    "checkpointer = InMemoryCheckpointer() in createAgent { }, " +
                    "or pass conversationId = null for a stateless run.",
            )
        }
    }

    suspend fun run(
        input: RunInput,
        conversationId: String?,
        context: C,
        structured: StructuredSpec?,
        emit: (suspend (AgentEvent) -> Unit)?,
        runIdOverride: String? = null,
        holdsDeadline: Boolean = true,
        turn: TurnSession? = null,
    ): AgentResult {
        requireHistory(conversationId)
        val modelCalls = modelCaller.runModelCalls(context)
        val runTimeout = timeout?.let(::RunTimeout)
        val outcome = RunOutcome<AgentResult>()
        val body: suspend () -> AgentResult = {
            if (conversationId != null && checkpointer != null) {
                threadLocks.withLock(conversationId) {
                    runLoop(input, conversationId, context, structured, emit, modelCalls, runTimeout, outcome, turn)
                }
            } else {
                runLoop(input, conversationId, context, structured, emit, modelCalls, runTimeout, outcome, turn)
            }
        }
        val stored = turn?.takeIf { it.restoredAs != null }?.durable?.let { durable ->
            RunFiles { durable.store.loadRun(durable.runId)?.let(::namedFiles).orEmpty().filter { it.run == null || it.run == durable.runId } }
        }
        val run = LoopRun(
            runIdOverride ?: java.util.UUID.randomUUID().toString(), modelCalls,
            recorder = turn?.durable?.recorder, above = turn?.above, limitNames = limitNames,
            keptOutput = turn?.durable?.let { durable -> durable::keptOutput },
            storedBudgets = turn?.above?.storedBudgets.orEmpty() +
                storedBudgets(middleware, context, turn?.durable?.store ?: executionStore),
            files = stored ?: input.counted,
            storeFailures = turn?.durable?.storeFailures,
        )
        val scoped: suspend () -> AgentResult = {
            try {
                withContext(run) { body() }
            } finally {
                modelCalls.close()
            }
        }
        val bounded: suspend () -> AgentResult = { runTimeout?.bound(scoped) ?: scoped() }
        val deadline = currentCoroutineContext()[RunDeadline]
        return try {
            outcome.under { if (deadline == null || !holdsDeadline) bounded() else deadline.nestedRun(bounded) }
        } catch (e: Throwable) {
            throw failedRun(e, run.calls.told(run.runId), run.calls.allKnown)
        } finally {
            if (turn == null) runEnded(run.runId)
        }
    }

    private suspend fun runLoop(
        input: RunInput,
        conversationId: String?,
        context: C,
        structured: StructuredSpec?,
        emit: (suspend (AgentEvent) -> Unit)?,
        modelCalls: RunModelCalls,
        runTimeout: RunTimeout?,
        outcome: RunOutcome<AgentResult>,
        session: TurnSession? = null,
    ): AgentResult {
        val messages = RunMessages()
        val tokens = (currentCoroutineContext()[KaitRun] as? LoopRun)?.tokens ?: AtomicReference(TokenTotals())
        fun usage(): Usage = tokens.get().usage
        var step = 0
        var repairsUsed = 0
        var reasksUsed = 0
        var inRepair = false
        val completedToolCalls = mutableListOf<String>()
        // Those of them whose turn, of an earlier format, did not keep how they ended.
        val keptToolCalls = mutableListOf<String>()

        fun countModelCalls() {
            val drained = modelCalls.drain()
            tokens.updateAndGet { it + drained }
        }

        fun snapshot(): AgentState {
            countModelCalls()
            return AgentState(java.util.Collections.unmodifiableList(messages.toList()), step, usage())
        }

        fun adopt(state: AgentState, previous: AgentState, replace: (List<Message>) -> Unit = messages::replace) {
            countModelCalls()
            if (state.messages !== previous.messages) replace(state.messages)
            tokens.updateAndGet { it.atLeast(state.usage) }
        }

        var failure: Throwable? = null
        var result: AgentResult? = null
        var loadedVersion: Long? = null
        var versionedStore: ConversationStore? = null
        var paused = false
        val restored = session?.restored as? TurnCheckpoint.Progressed
        val resumed = restored as? TurnCheckpoint.Tools
        // The request a failed model step had prepared: its resume sends the same one, without the hooks that prepared it.
        var prepared = restored as? TurnCheckpoint.Model
        // The step before this model call, when the outcome of a write in it is unknown. The turn stays at that step until
        // the next one's calls are known, so a resume finds the write unsettled and reads what it was reconciled to.
        var unsettled: TurnCheckpoint.Tools? = null
        val loopRun = currentCoroutineContext()[KaitRun] as? LoopRun
        val ends = loopRun?.calls ?: RunCalls()
        val settledFrom = restored?.progress?.settledFrom ?: 0
        if (restored == null) ends.allKnown = true
        // The model's last reply while its calls are not all answered: where the turn ends there, the rest never started.
        var reply = resumed?.let { OpenReply(it.progress.step, it.calls, it.results.keys) }
        val storeFailures = session?.durable?.storeFailures ?: StoreFailures()

        val turnLimits = TurnLimits(middleware, loopRun, restored?.progress?.limits.orEmpty(), ends)

        /** How far the turn came, for the checkpoint it saves next. */
        fun progress(limits: Map<String, LimitCount> = turnLimits.counts(step)): TurnProgress {
            countModelCalls()
            val totals = tokens.get()
            return TurnProgress(
                conversationId, conversationId?.let { historyMode(checkpointer) }, loadedVersion, messages.toList(),
                messages.ids, messages.discardedIds, step, reasksUsed, totals.input, totals.output, keptToolCalls.toList(),
                providerAttempts = loopRun?.providerAttemptCount() ?: 0,
                limits = limits,
                settled = ends.settled(),
                settledFrom = settledFrom,
                children = ends.children(),
            )
        }

        /** Keeps for whoever reads the run's calls when each write of [turn] began whose outcome is not known. */
        suspend fun noteOpen(turn: TurnSession) {
            if (ends.holdUnknown()) ends.open = turn.openSteps()
        }

        /** This result of the run with all that it counted and what became of its calls. */
        fun AgentResult.ofRun(): AgentResult = withMessages(messages.toList())
            .withUsage(usage())
            .withRunId(loopRun?.runId ?: "")
            .withProviderAttempts(loopRun?.providerAttemptCount() ?: 0)
            .withToolCalls(ends.told(loopRun?.runId ?: ""))
            .withAllToolCallsRecorded(ends.allKnown)

        /** The turn's checkpoint at a step whose [calls] are known, with the [results] the calls already have. */
        fun toolsCheckpoint(
            calls: List<ToolCall>,
            visible: Set<String>?,
            results: Map<Int, ToolResult>,
            bindings: Map<Int, ApprovalBinding>,
            unasked: Set<Int>,
            overLimit: Map<Int, OverLimit>,
            writeCalls: Set<Int> = calls.indices.filterTo(mutableSetOf()) { toolsByName[calls[it].name]?.writes == true },
        ): TurnCheckpoint.Tools = TurnCheckpoint.Tools(
            progress(turnLimits.counts(step, calls, results.keys)), calls, visible, results, calls.map { declarationOf(toolsByName[it.name]) }, bindings, unasked = unasked,
            writeCalls = writeCalls, overLimit = overLimit,
        )

        /**
         * The checkpoint of a step entered with [entered], when a write among its [results] has an unknown outcome; that
         * of a child agent call holds the call's result, since its child has ended and is only read back.
         */
        fun unsettledIn(entered: TurnCheckpoint.Tools, results: List<ToolResult>?): TurnCheckpoint.Tools? =
            (if (entered.calls.any { it.name in childNames }) session?.delegated ?: entered else entered)
                .takeIf { results.orEmpty().any { it.outcome == ToolCallOutcome.Unknown } }

        /** What the turn is saved as before each attempt of a model call sent with [prefix], under the counts so far. */
        fun modelCheckpoint(limits: Map<String, LimitCount>, prefix: List<Message>): TurnCheckpoint {
            val now = progress(limits)
            return unsettled?.let { it.withProgress(it.progress.withSpent(now)) } ?: TurnCheckpoint.Model(now, prefix)
        }

        fun operationId(index: Int): String = operationIdFor(loopRun?.runId ?: "", step, index)

        fun appendToolResults(toolCalls: List<ToolCall>, toolResults: List<ToolResult>) {
            toolCalls.forEachIndexed { index, call ->
                val ended = ends[CallPosition(step, index)]
                if (ended?.ran ?: (toolResults[index].outcome != ToolCallOutcome.Rejected)) {
                    completedToolCalls += call.name
                    if (ended == null) keptToolCalls += call.name
                }
            }
            reply = null
            for ((call, toolResult) in toolCalls.zip(toolResults)) {
                messages.append(
                    Message.ToolOutput(
                        toolCallId = toolResult.toolCallId,
                        text = toolResult.text,
                        isError = toolResult.isError,
                        toolName = call.name,
                    ).withParts(toolResult.content.parts),
                )
            }
        }

        /** Finishes [turn], which ended with [ended], or with the answer [text] when that is null; with [stop], for that request. */
        suspend fun finishTurn(turn: TurnSession, ended: Throwable?, text: String, stop: StopSeen? = null) = turn.finish(
            turn.lineage.child?.let {
                val totals = tokens.get()
                val charge = ChildCharge(loopRun?.providerAttemptCount() ?: 0, totals.input, totals.output)
                val writes = turn.writes(if (childNames.isEmpty()) -1 else step)
                if (ended == null) {
                    ChildReceipt(completed = true, text, null, charge, writes)
                } else {
                    ChildReceipt(completed = false, "", recordCode(ended), charge, writes)
                }
            },
            ends.children().takeIf { settledFrom == 0 },
            stop,
        ) { stored ->
            reply?.let { open -> open.notStarted(stored, ends.positions()) { toolPipeline.toolNamed(open.calls[it].name)?.writes } }.orEmpty()
        }

        fun stopped(turn: TurnSession, request: StopRequest): AgentResult {
            turn.stopped = request.withSeen(true)
            return AgentResult(text = "", messages = messages.toList(), usage = usage(), finishReason = FinishReason.ToolCalls).ofRun()
        }

        /**
         * Ends [turn] where it is, for the [request] to stop it came to: at rest, so that a resume goes on from there, or
         * finished without an answer, its open child run first. No history is saved and no afterAgent runs. Over a write
         * whose outcome is not known, which [interrupted] tells of when a child run made it, a turn is not finished: it stays
         * open, its state says that it came to the request, and a resume finishes it once the write is reconciled.
         */
        suspend fun stopTurn(turn: TurnSession, request: StopRequest, interrupted: Throwable?): AgentResult {
            val at = turn.stopsAt?.invoke() ?: throw IllegalStateException("A turn looks for a request to stop only where it can stop.")
            val seen = turn.stopSeen(step)
            if (request.resumable) {
                turn.save(at, RunStatus.Waiting, seen)
                turn.durable.recorder?.exit(turn.durable.version, null)
                noteOpen(turn)
            } else {
                try {
                    turnTools.closeChild(turn, at)
                    turn.settledEnd(null)?.let { throw it }
                } catch (e: ExecutionConflictException) {
                    val open = interrupted?.takeIf { it.isConflict(ExecutionConflictReason.StepOutcomeUnknown) } ?: e
                    if (open.isConflict(ExecutionConflictReason.StepOutcomeUnknown)) turn.save(at, RunStatus.Running, seen)
                    noteOpen(turn)
                    throw open
                }
                despiteCancellation(cleanupTimeout) { finishTurn(turn, turn.durable.stopRefusal(), "", seen) }
                outcome.decide(inTime = true)
            }
            return stopped(turn, request)
        }


        /** Whether a request to stop decides how a turn that failed with [error] ends: not over a cancellation or a failed store. */
        fun stopsOver(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(CAUSES).any { it.isStopRefusal } ||
            !(error is CancellationException || error is CutOffException || isFatal(error) || storeFailures.caused(error))

        try {
            // A turn stopped among its calls is saved once they were read back, before one of them runs.
            session?.restored?.takeIf { it !is TurnCheckpoint.Tools }?.let { stopped -> session.touch { stopped } }
            val history = if (restored != null) {
                emptyList()
            } else if (conversationId != null && checkpointer != null) {
                storeFailures.noting {
                    when (val versioning = checkpointer.versioning) {
                        is CheckpointVersioning.CompareAndSet -> versioning.store.load(conversationId)
                            .also { loadedVersion = it.version; versionedStore = versioning.store }.messages
                        CheckpointVersioning.LastWriterWins -> checkpointer.load(conversationId)
                    }
                }
            } else {
                emptyList()
            }
            if (restored != null) {
                val progress = restored.progress
                messages.restore(progress.messages, progress.messageIds, progress.discarded)
                step = progress.step
                reasksUsed = progress.reasksUsed
                // A call whose step holds more than its message is told as its step has it.
                val steps = session?.durable?.takeIf { progress.settled.any { it.kept } }
                    ?.let { durable -> durable.mutex.withLock { durable.loadOrCreate() } }
                progress.settledWithEnds(steps, resumed?.results.orEmpty()).forEach(ends::settled)
                progress.children.forEach(ends::handedOver)
                keptToolCalls += progress.keptToolCalls
                completedToolCalls += keptToolCalls
                // Those of the step it stopped in are named once the step has all its results.
                completedToolCalls += progress.settled.filter { it.ran && it.at.step < step }.map { it.tool }
                tokens.set(TokenTotals(progress.inputTokens, progress.outputTokens))
                // Limits count the whole turn: the counts before it stopped go on, whichever process resumes it.
                loopRun?.providerAttempts?.set(progress.providerAttempts)
                turnLimits.restore()
                // Those of the step it stopped in are known once that step is read.
                if (resumed == null) ends.allKnown = settledFrom == 0
                loadedVersion = progress.conversationVersion
                versionedStore = (checkpointer?.versioning as? CheckpointVersioning.CompareAndSet)?.store
            } else {
                history.forEach(messages::append)
                messages.append(Message.User(input.text, input.files))
            }
            // A turn's beforeAgent runs once, before its first model request; a resume after it continues the same turn.
            if (restored == null) {
                for (mw in middleware) {
                    currentCoroutineContext().ensureActive()
                    val before = snapshot()
                    adopt(mw.beforeAgent(before, context), before)
                }
            }
            // The turn had its answer when it stopped: only its conversation is still to be saved.
            if (restored is TurnCheckpoint.Committing) result = restored.result(loopRun?.runId ?: "")
            if (resumed != null) {
                val stored = session!!.durable.let { durable -> durable.mutex.withLock { durable.loadOrCreate() } }
                turnLimits.countReached(resumed, stored)
                resumed.standing(stored) { toolPipeline.toolNamed(it.name)?.writes ?: true }.forEach(ends::noted)
                ends.allKnown = settledFrom == 0
                val visible = resumed.visibleTools?.let { (toolsByName.keys + listOfNotNull(toolPipeline.readingTool?.name)) intersect it }
                val toolResults = turnTools.execute(
                    session, resumed.calls, context, emit, visible, step, resumed.results, resumed.bindings, resumed.link,
                    resumed.unasked, resumed.overLimit,
                ) { results, bindings ->
                    toolsCheckpoint(
                        resumed.calls, resumed.visibleTools, results, bindings, resumed.unasked, resumed.overLimit,
                        resumed.writeCallsIn(stored, toolsByName),
                    )
                }
                if (toolResults == null) {
                    paused = true
                } else {
                    unsettled = unsettledIn(resumed, toolResults)
                    appendToolResults(resumed.calls, toolResults)
                    step++
                }
            }

            while (!paused && result == null) {
                currentCoroutineContext().ensureActive()
                if (step >= maxSteps) {
                    countModelCalls()
                    throw MaxStepsExceededException(
                        maxSteps, usage(), messages.visible, completedToolCalls.toList(),
                    )
                }
                val again = prepared.also { prepared = null }
                for (mw in if (again == null) middleware else emptyList()) {
                    currentCoroutineContext().ensureActive()
                    countModelCalls()
                    val before = AgentState(
                        java.util.Collections.unmodifiableList(messages.visible),
                        step,
                        usage(),
                    )
                    adopt(mw.beforeModel(before, context), before, messages::replaceVisible)
                }

                val prefix = again?.prefix ?: modelCaller.systemMessages(structured?.schema, context, snapshot())
                val reading = if (inRepair) null else reading(ends)
                val request = ModelRequest(
                    model = model,
                    messages = prefix + messages,
                )
                    .withTools(if (inRepair) emptyList() else toolSpecs + listOfNotNull(reading))
                    .withStep(step)
                    .withTemperature(temperature)
                    .withResponseSchema(structured?.schema, structured?.schemaName)
                val priorAssistants = messages.filterIsInstance<Message.Assistant>()
                val visibleTools = java.util.concurrent.atomic.AtomicReference<Set<String>?>(null)
                // Each attempt is counted in the turn before it is sent, so an attempt whose answer never came is not lost.
                // The limits count the model call once, however many resumes it takes, so the turn keeps them as they were.
                val limits = turnLimits.counts(step)
                var savedTokens: Long? = null
                val beforeSend: (suspend () -> Unit)? = session?.let { kept ->
                    {
                        savedTokens = null
                        kept.save(RunStatus.Running) { modelCheckpoint(limits, prefix) }
                        savedTokens = tokens.get().total
                    }
                }
                session?.stopsAt = { modelCheckpoint(limits, prefix) }
                val beforeAttempt: (suspend () -> Unit)? = session?.let { kept -> { kept.durable.requireNoStop() } }
                val (response, providerUsage) = try {
                    modelCaller.callModel(
                        request, context, emit, beforeAttempt = beforeAttempt, beforeSend = beforeSend, reading = reading,
                    ) { sent ->
                        val shown = sent.tools.map { it.name }.toSet()
                        visibleTools.updateAndGet { current -> if (current == null) shown else shown intersect current }
                    }
                } catch (e: Throwable) {
                    // The turn goes on after this failure, so what the last attempt used is saved with it; after a store that
                    // failed or refused, nothing more is changed.
                    val used = savedTokens?.let { tokens.get().total > it } == true
                    if (session != null && used && keepsTurn(e) && e !is StoreConnectionException && e !is ExecutionConflictException) {
                        try {
                            despiteCancellation(cleanupTimeout) { session.save(RunStatus.Running) { modelCheckpoint(limits, prefix) } }
                        } catch (unsaved: Exception) {
                            e.addSuppressed(unsaved)
                        }
                    }
                    throw e
                }
                // A middleware that answers a refused attempt itself does not take the turn past the request to stop.
                session?.stopping?.let { throw session.durable.stopRefusal() }
                reply = OpenReply(step, response.message.toolCalls)
                response.refusal?.takeIf { it.isNotBlank() }?.let {
                    throw ModelRefusalException(it)
                }
                // Asking again sends the filter the same request, so a cut typed answer ends the run like a refusal.
                if (structured != null && response.finishReason == FinishReason.ContentFilter) {
                    throw ModelRefusalException(
                        "The provider's content filter cut the reply short (finishReason = ContentFilter), so there is no " +
                            "complete typed answer.",
                    )
                }
                messages.append(response.message)
                val spent = providerUsage ?: response.usage ?: Usage()
                tokens.updateAndGet { it + spent }
                val preHookMessages = messages.toList()
                val turn = LoopTurn()
                for (mw in middleware.asReversed()) {
                    currentCoroutineContext().ensureActive()
                    val before = snapshot()
                    try {
                        adopt(mw.afterModel(turn, before, context), before)
                    } catch (_: Reasked) {
                    }
                    if (turn.feedback != null || turn.misuse != null) break
                }
                turn.closed = true
                turn.misuse?.let {
                    throw KaitConfigurationException("KAIT-E122", it)
                }

                val lastAssistant = messages
                    .filterIsInstance<Message.Assistant>()
                    .lastOrNull()
                val effectiveMessage = if (
                    lastAssistant == null || priorAssistants.any { it === lastAssistant }
                ) {
                    Message.Assistant("")
                } else {
                    lastAssistant
                }
                val toolCalls = effectiveMessage.toolCalls
                reply = OpenReply(step, toolCalls)
                if ((response.message.text.isNotBlank() || response.message.toolCalls.isNotEmpty()) &&
                    effectiveMessage.text.isBlank() && toolCalls.isEmpty() &&
                    turn.feedback == null
                ) {
                    throw blankedAnswer()
                }
                val feedback = turn.feedback
                if (feedback != null) {
                    if (emit != null && !streamOnlyAcceptedText) throw reaskOnStream()
                    if (reasksUsed >= maxReasks) {
                        throw AnswerRejectedException(
                            feedback, reasksUsed + 1,
                            messages.visible.filter { it !== effectiveMessage },
                        )
                    }
                    reasksUsed++
                    val notExecuted = notExecuted(toolCalls)
                    val ask = Message.User(feedback)
                    (notExecuted + ask).forEach(messages::append)
                    (notExecuted + ask + effectiveMessage).forEach(messages::discard)
                    reply = null
                    step++
                    continue
                }
                val lastMessage = messages.lastOrNull()
                if (lastMessage is Message.User &&
                    preHookMessages.none { it === lastMessage }
                ) {
                    throw unansweredUserMessage()
                }
                if (emit != null && streamOnlyAcceptedText &&
                    effectiveMessage.text.isNotEmpty()
                ) {
                    emit(AgentEvent.Token(effectiveMessage.text))
                }
                if (toolCalls.isEmpty() || inRepair ||
                    (structured != null && response.finishReason == FinishReason.Length)
                ) {
                    val validation = when {
                        structured == null -> null
                        response.finishReason == FinishReason.Length -> StructuredValidation(
                            "reply truncated (finishReason=LENGTH)",
                            StructuredOutputFailure.Truncated,
                            rawReply = effectiveMessage.text,
                        )
                        toolCalls.isNotEmpty() -> StructuredValidation(
                            "tool calls are not allowed while repairing structured output",
                            StructuredOutputFailure.Schema,
                        )
                        else -> structured.validate(effectiveMessage.text)
                    }
                    val validationError = validation?.error
                    if (validationError == null) {
                        messages.removeDiscarded(effectiveMessage)
                        result = AgentResult(
                            text = effectiveMessage.text,
                            messages = messages.toList(),
                            usage = usage(),
                            finishReason = if (
                                response.finishReason == FinishReason.ToolCalls
                            ) {
                                FinishReason.Stop
                            } else {
                                response.finishReason
                            },
                        )
                        break
                    }
                    if (repairsUsed >= structuredRepairAttempts) {
                        val domainReason = when (validation.kind) {
                            StructuredOutputFailure.Domain -> ": $validationError"
                            StructuredOutputFailure.Truncated ->
                                ": reply truncated (finishReason=LENGTH); raise the " +
                                    "provider max output tokens or shorten the prompt"
                            else -> ""
                        }
                        throw StructuredOutputException(
                            StructuredOutputFailure.RepairsExhausted,
                            "Structured output for ${structured!!.typeName} failed " +
                                "validation after ${repairsUsed + 1} attempt(s)$domainReason. " +
                                "Inspect exception.causeKind, simplify the type, " +
                                "or raise structuredRepairAttempts.",
                            causeKind = validation.kind,
                            attempts = repairsUsed + 1,
                            field = validation.field,
                            rawReply = validation.rawReply,
                        )
                    }
                    repairsUsed++
                    inRepair = true
                    val repairPrompt = Message.User(repairMessage(validation))
                    messages.append(repairPrompt)
                    messages.discard(effectiveMessage)
                    messages.discard(repairPrompt)
                    reply = null
                    continue
                }

                if (step >= maxSteps - 1 && response.finishReason != FinishReason.Length) {
                    countModelCalls()
                    throw MaxStepsExceededException(
                        maxSteps, usage(), messages.visible, completedToolCalls.toList(),
                    )
                }
                unsettled = null
                val toolResults = if (response.finishReason == FinishReason.Length) {
                    toolCalls.mapIndexed { index, call ->
                        toolPipeline.refuse(
                            call,
                            operationId(index),
                            CallPosition(step, index),
                            "Model output was truncated (finishReason=LENGTH) during " +
                                "tool call '${call.name}', so it was not executed. " +
                                "Call the tool again with complete arguments.",
                            emit,
                            reason = "arguments",
                        )
                    }
                } else if (session != null) {
                    val visible = visibleTools.get()
                    val asked = toolsCheckpoint(toolCalls, visible, emptyMap(), emptyMap(), unasked = emptySet(), overLimit = emptyMap())
                    val room = LimitRoom(session.durable.store::limitTotal)
                    val unasked = turnTools.unasked(session, asked, context, room)
                    val entered = asked.withUnasked(unasked).withOverLimit(room.over)
                    session.save(entered, RunStatus.Running)
                    turnTools.execute(
                        session, toolCalls, context, emit, visible, step, emptyMap(), emptyMap(), null, unasked, room.over,
                    ) { results, bindings ->
                        toolsCheckpoint(toolCalls, visible, results, bindings, unasked, room.over)
                    }.also { results -> unsettled = unsettledIn(entered, results) }
                } else {
                    // Nothing of a step runs when one of its calls needs a person and this run cannot pause for one.
                    toolCalls.firstOrNull { toolsByName[it.name]?.approval != null }?.let {
                        throw approvalNeededError(it.name, "invoke and stream")
                    }
                    // Nor when one counts toward a limit over every run, which only a step can hold.
                    toolCalls.firstOrNull { toolsByName[it.name]?.limits?.isNotEmpty() == true }?.let {
                        throw limitNeedsStepError(it.name, "invoke and stream")
                    }
                    // Nor when one hands work to a child agent, whose run only a turn keeps.
                    toolCalls.firstOrNull { it.name in childNames }?.let { throw outsideTurn(it.name) }
                    toolBatch.executeTools(toolCalls, context, emit, visibleTools.get(), step)
                }
                if (toolResults == null) {
                    paused = true
                    break
                }
                appendToolResults(toolCalls, toolResults)
                step++
            }
            if (paused) {
                countModelCalls()
                result = AgentResult(text = "", messages = messages.toList(), usage = usage(), finishReason = FinishReason.ToolCalls)
            } else {
                // An answer that came after the cancellation is not saved: the caller never gets it.
                currentCoroutineContext().ensureActive()
            }
        } catch (e: Throwable) {
            failure = ownFailure(e, RUN_CODE)
        }

        countModelCalls()
        val run = currentCoroutineContext()[KaitRun]
        val interrupted = failure
        if (session != null && (paused || interrupted != null && stopsOver(interrupted))) {
            try {
                // One that asked while the turn was saved as waiting saw it at work, and a child run stops on its own.
                if (interrupted == null || session.childOpen) session.durable.stopAsked()
                session.stopping?.let { return outcome.keep(stopTurn(session, it, interrupted)) }
            } catch (e: Throwable) {
                failure = ownFailure(e, "A store call").also { if (interrupted != null && it !== interrupted) it.addSuppressed(interrupted) }
            }
        }
        if (session != null) {
            try {
                // Whoever asked finishes a run they find waiting, also one that is only being saved as waiting here.
                failure?.takeIf { it.isConflict(ExecutionConflictReason.RunFinished) }?.let { session.durable.finishedByStop() }?.let {
                    outcome.decide(inTime = true)
                    return outcome.keep(stopped(session, it))
                }
            } catch (e: Throwable) {
                failure = ownFailure(e, "A store call")
            }
        }
        // A paused turn has not ended: no history is saved and no afterAgent runs until it completes or fails.
        if (paused && failure == null) {
            session?.durable?.let { it.recorder?.exit(it.version, null) }
            return result!!.ofRun()
        }
        // Checked before the answer is saved and any hook runs, so an open turn has neither to repeat.
        if (session != null && (failure == null || !(keepsTurn(failure) || storeFailures.caused(failure) || session.childOpen))) {
            failure = session.settledEnd(failure)
            noteOpen(session)
        }
        var commitFailure: Throwable? = null
        var committedResult: AgentResult? = null
        var saved = false
        if (failure == null) {
            committedResult = result!!.ofRun()
            if (conversationId != null && checkpointer != null) {
                val answer = committedResult
                fun committing(cleanup: Boolean) = TurnCheckpoint.Committing(progress(), answer.text, answer.finishReason, cleanup)
                try {
                    // The answer is in the turn before its conversation is saved, so a resume never asks for another.
                    if (restored !is TurnCheckpoint.Committing) session?.save(RunStatus.Running) { committing(cleanup = false) }
                    val store = versionedStore
                    when {
                        // The resume read the turn back from its conversation: that save landed.
                        restored is TurnCheckpoint.Committing && restored.saved -> Unit
                        store != null -> {
                            val expected = loadedVersion ?: throw changedSetup(
                                run?.runId ?: "",
                                "its conversation '$conversationId' has no loaded version for its compare-and-set checkpointer",
                            )
                            store.save(conversationId, committedResult.messages, expected)
                        }
                        else -> checkpointer.save(conversationId, committedResult.messages)
                    }
                    saved = true
                } catch (e: ExecutionConflictException) {
                    commitFailure = e
                } catch (e: ConversationVersionConflictException) {
                    commitFailure = e
                } catch (e: KaitConfigurationException) {
                    commitFailure = e
                } catch (e: Exception) {
                    commitFailure = if (e is CancellationException && !cancelledInside(e)) e else CheckpointException(
                        committedResult,
                        "Run '${run?.runId}' has its answer, but the checkpointer failed to save the history of " +
                            "conversation '$conversationId': ${e.message}. The outcome of the save is uncertain and tools " +
                            "may already have run, so it is not safe to rerun the request blindly. The answer is in " +
                            "exception.result; fix the checkpointer before the next run on this conversation." +
                            if (session == null) "" else " Then resume run '${run?.runId}', which keeps its state.",
                        e,
                    )
                }
                // The hooks may have effects of their own, so a turn that stops among them is not run through them again.
                if (saved && session != null && middleware.any { !it.isBuiltIn() && it.runsAfterAgent }) {
                    try {
                        despiteCancellation(cleanupTimeout) { session.save(RunStatus.Running) { committing(cleanup = true) } }
                    } catch (e: Exception) {
                        commitFailure = ownFailure(e, "A store call")
                    }
                }
            }
        }
        // A cancellation while the conversation was saved is the run's own, as one before it: that save did not fail.
        val failed = failure ?: commitFailure
        val timedOut = if (failed is TimeoutCancellationException && !currentCoroutineContext().isActive) {
            currentCoroutineContext()[RunDeadline]?.timeout() ?: runTimeout?.takeIf { it.expired() }?.timeout()
        } else {
            null
        }
        val end: RunEnd = when {
            failed == null -> RunEnd.Completed(committedResult!!)
            timedOut != null -> RunEnd.Failed(timedOut)
            failed is CancellationException -> RunEnd.Cancelled
            else -> RunEnd.Failed(failed)
        }
        // A conversation that holds the answer has decided the turn, though a limit expired during that save.
        val inTime = saved || currentCoroutineContext().isActive
        if (end is RunEnd.Completed) outcome.decide(inTime)
        var afterFailure = afterAgentHooks(middleware, cleanupTimeout, end, context, ::snapshot, ::adopt)
        val completedResult = committedResult?.takeIf { commitFailure == null && afterFailure == null }
        val finalText = completedResult?.let { textAfterHooks(it, messages) }.orEmpty()
        val blanked = completedResult?.takeIf { it.text.isNotBlank() && finalText.isBlank() }?.let { blankedByAfterAgent() }
        // A turn that completed or failed for good is finished after its afterAgent hooks, as `Completed` is sent
        // after them, and its history and arguments leave the run's state; one that can still be resumed or
        // reconciled keeps them, and so does one whose child run is still open, whose store failed or
        // which has a write without a known outcome.
        val ended = failed ?: afterFailure ?: blanked
        // A turn that completed is recorded by the save that finishes it, so its record never says done before that.
        if (ended != null) session?.durable?.let { it.recorder?.exit(it.version, timedOut ?: ended) }
        val open = session != null &&
            (session.unsettled || ended != null && (keepsTurn(ended) || storeFailures.caused(ended) || session.childOpen))
        if (session != null && !open) {
            try {
                // Once the outcome is decided, a cancellation no longer keeps the turn from ending.
                if (inTime) despiteCancellation(cleanupTimeout) { finishTurn(session, ended, finalText) } else finishTurn(session, ended, finalText)
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (ended != null) {
                    ended.addSuppressed(e)
                } else {
                    val unfinished = ownFailure(e, "A store call")
                    afterFailure = unfinished
                    session.durable.let { it.recorder?.exit(it.version, unfinished) }
                }
            }
        }

        if (failed != null) {
            // A limit that called code set for itself may end after the run's, whose timeout is the one the caller gets.
            val limit = cancellation()
            val thrown = timedOut?.also { if (failed !== limit && failed.cause !== limit) it.addSuppressed(failed) } ?: failed
            afterFailure?.takeIf { it !== thrown }?.let { thrown.addSuppressed(it) }
            throw thrown
        }
        if (afterFailure != null) throw afterFailure
        if (blanked != null) throw blanked

        countModelCalls()
        return outcome.keep(committedResult!!.withText(finalText).ofRun())
    }
}

/**
 * The calls of this resumed step to a tool that writes: those the turn kept, or for a turn of an earlier format those to a
 * tool of [toolsByName] that does, and those whose step in [stored] was started.
 */
private fun TurnCheckpoint.Tools.writeCallsIn(stored: StoredRun, toolsByName: Map<String, Tool>): Set<Int> =
    writeCalls ?: calls.indices.filterTo(mutableSetOf()) { index ->
        toolsByName[calls[index].name]?.writes == true || stored.toolRecord(turnStep(progress.step, index))?.intent != null
    }

/** How many causes of a failure are looked through for a refusal to go on in a run that was asked to stop. */
private const val CAUSES = 16

private fun Throwable.isConflict(reason: ExecutionConflictReason): Boolean = this is ExecutionConflictException && this.reason == reason

/** The code a run calls outside its model calls and tool calls, which name themselves when they are cut off. */
private const val RUN_CODE: String =
    "A beforeAgent, beforeModel or afterModel hook, the dynamic system prompt, or a history or store call"

/** The text of [result] once the afterAgent hooks left [messages]: their last answer's, or none when they dropped it. */
private fun textAfterHooks(result: AgentResult, messages: List<Message>): String {
    val last = messages.filterIsInstance<Message.Assistant>().lastOrNull()
    return when {
        last == null -> ""
        last === result.messages.filterIsInstance<Message.Assistant>().lastOrNull() -> result.text
        result.messages.any { it === last } -> ""
        else -> last.text
    }
}

private fun blankedByAfterAgent(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "afterAgent deleted or blanked the completed answer, so the " +
        "run would succeed with an empty reply. Keep an assistant " +
        "message or rewrite it to non-blank text; use a guardrail " +
        "or reask(feedback) to reject an answer explicitly. " +
        "History was already committed before afterAgent hooks, " +
        "so the committed answer remains in saved history.",
)

internal class StructuredValidation(
    val error: String,
    val kind: StructuredOutputFailure,
    val field: String? = null,
    val rawReply: String? = null,
)

internal class StructuredSpec(
    val schema: kotlinx.serialization.json.JsonObject,
    val schemaName: String,
    val typeName: String,
    val validate: (String) -> StructuredValidation?,
)

private fun repairMessage(validation: StructuredValidation): String = when {
    validation.error.startsWith("no JSON object") ->
        "Your previous reply contained no JSON object. Reply with only " +
            "the JSON object matching the required schema, no other text " +
            "and no tool calls."
    validation.kind == StructuredOutputFailure.Parse ->
        "Your previous reply was not valid JSON (${validation.error}). " +
            "Reply with only the JSON object, using quoted keys and " +
            "double-quoted strings, no other text and no tool calls."
    validation.kind == StructuredOutputFailure.Domain ->
        "Your previous reply was valid JSON but failed validation " +
            "(${validation.error}). Correct the values and reply with " +
            "only the JSON object, no other text and no tool calls."
    validation.kind == StructuredOutputFailure.Truncated ->
        "Your previous reply was truncated before the JSON object was " +
            "complete. Reply again with only the complete JSON object, " +
            "as compactly as possible, no other text and no tool calls."
    else ->
        "Your previous reply did not match the required schema " +
            "(${validation.error}). Reply with only the JSON object " +
            "matching the schema, no other text and no tool calls."
}

/** A conversation the code of this coroutine runs in, under [locks], inside those of [outer]. */
private class HeldConversation(
    private val locks: ThreadLocks,
    private val conversationId: String,
    private val outer: HeldConversation?,
) : AbstractCoroutineContextElement(HeldConversation) {
    /** Set when the run gave the conversation up: a coroutine that outlives it may then wait for it as any other. */
    @Volatile
    var released: Boolean = false

    fun holds(locks: ThreadLocks, conversationId: String): Boolean =
        generateSequence(this) { it.outer }.any { it.locks === locks && it.conversationId == conversationId && !it.released }

    companion object Key : CoroutineContext.Key<HeldConversation>
}

/** One run at a time for each conversation. A call from inside a run that holds its conversation is refused (KAIT-E149). */
private class ThreadLocks {
    private class Entry {
        val mutex = Mutex()
        var refs = 0
    }

    private val entries = HashMap<String, Entry>()

    suspend fun requireNotHeld(conversationId: String) {
        if (currentCoroutineContext()[HeldConversation]?.holds(this, conversationId) == true) throw heldByCaller(conversationId)
    }

    suspend fun <T> withLock(conversationId: String, block: suspend () -> T): T {
        requireNotHeld(conversationId)
        val outer = currentCoroutineContext()[HeldConversation]
        val entry = synchronized(entries) {
            entries.getOrPut(conversationId) { Entry() }.also { it.refs++ }
        }
        try {
            return entry.mutex.withLock {
                val held = HeldConversation(this, conversationId, outer)
                try {
                    withContext(held) { block() }
                } finally {
                    held.released = true
                }
            }
        } finally {
            synchronized(entries) {
                if (--entry.refs == 0) entries.remove(conversationId, entry)
            }
        }
    }

    private fun heldByCaller(conversationId: String): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E149",
        "Conversation '$conversationId' was asked for by code of a run that holds it, such as a tool or a hook: an agent runs " +
            "one call of a conversation at a time, so this call would wait for its own caller until the timeout. This call " +
            "did nothing. Pass another conversationId, or none, or make the call after the run that holds the conversation.",
    )
}
