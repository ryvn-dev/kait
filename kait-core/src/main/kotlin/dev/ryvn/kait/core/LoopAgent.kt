@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentCalls
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

internal class LoopAgent<C>(
    private val spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
) : Agent<C>(), AgentCalls<C> {
    override val calls: AgentCalls<C> get() = this

    private val tools: List<Tool> = spec.tools
    private val checkpointer: Checkpointer? = spec.checkpointer
    private val maxParallelTools: Int = spec.maxParallelTools
    private val timeout: Duration? = spec.timeout
    private val throwOnToolError: Boolean = spec.throwOnToolError
    private val toolFailures: ToolFailureMode = if (throwOnToolError) ToolFailureMode.Throw else ToolFailureMode.Return

    private val toolSpecs: List<ToolSpec> = tools.map { it.spec }
    private val toolsByName: Map<String, Tool> = tools.associateBy { it.name }
    private val toolPipeline = ToolPipeline(spec, middleware) { admission, approval, now -> admitApproved(admission, approval, now) }
    private val toolBatch = ToolBatch(toolPipeline, toolsByName, maxParallelTools, toolFailures)
    private val turnTools = TurnTools(toolPipeline, toolsByName, toolFailures, timeout, ::pendingApproval)
    private val modelCaller = ModelCaller(spec, middleware)
    private val runScopes = RunScopes(spec, middleware, toolSpecs, toolsByName, toolPipeline, modelCaller)
    private val loop = RunLoop(spec, middleware, toolSpecs, toolsByName, toolPipeline, toolBatch, turnTools, modelCaller)
    private val executionStore: ExecutionStore? = spec.executionStore

    @ExperimentalKaitApi
    override fun manifest(): JsonObject = spec.manifest(middleware)

    override suspend fun invoke(
        message: String,
        context: C,
        conversationId: String?,
    ): AgentResult =
        loop.run(message, conversationId, context, structured = null, emit = null)

    @ExperimentalKaitApi
    override suspend fun <T> invokeStructuredOutput(
        message: String,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> = loop.invokeStructuredOutput(message, context, output, conversationId)

    override fun stream(
        message: String,
        context: C,
        conversationId: String?,
    ): Flow<AgentEvent> = streamRun(message, conversationId, context, newRunId = { java.util.UUID.randomUUID().toString() })

    @ExperimentalKaitApi
    override fun stream(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
    ): Flow<AgentEvent> {
        require(runId.isNotBlank()) {
            "stream needs a non-blank runId: pass a stable id for the run, such as one derived from the request's intent."
        }
        return streamRun(message, conversationId, context, newRunId = { runId })
    }

    private fun streamRun(
        message: String,
        conversationId: String?,
        context: C,
        newRunId: () -> String,
        turn: TurnSession? = null,
        onResult: ((AgentResult) -> Unit)? = null,
    ): Flow<AgentEvent> = flow {
        val deadline = currentCoroutineContext()[RunDeadline]
        var held: DisposableHandle? = null
        try {
            coroutineScope {
                val events = Channel<StreamDelivery>(Channel.BUFFERED)
                val producerFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                val streamRunId = newRunId()
                val stamper = AgentEventStamper(streamRunId)
                val producer = launch {
                    try {
                        val result = loop.run(
                            message,
                            conversationId,
                            context,
                            structured = null,
                            emit = { event ->
                                val startsWrite = event is AgentEvent.ToolStarted && toolsByName[event.name]?.writes == true
                                val taken = if (startsWrite) CompletableDeferred<Unit>() else null
                                events.send(StreamDelivery(stamper.stamp(event), taken))
                                taken?.await()
                            },
                            runIdOverride = streamRunId,
                            holdsDeadline = false,
                            turn = turn,
                        )
                        onResult?.invoke(result)
                        events.send(
                            StreamDelivery(
                                stamper.stamp(AgentEvent.Completed(result.text, result.usage, result.finishReason)),
                                taken = null,
                            ),
                        )
                    } catch (e: Throwable) {
                        producerFailure.set(e)
                    } finally {
                        events.close()
                    }
                }
                held = deadline?.hold { cause, _ -> producer.cancel(cause) }
                try {
                    for (delivery in events) {
                        emit(delivery.event)
                        delivery.taken?.complete(Unit)
                    }
                } catch (e: Throwable) {
                    producer.cancel()
                    throw e
                }
                producer.join()
                producerFailure.get()?.let { failure ->
                    throw if (failure is TimeoutCancellationException && deadline != null) {
                        deadline.timedOut(failure)
                    } else {
                        failure
                    }
                }
            }
        } finally {
            held?.dispose()
        }
    }

    @ExperimentalKaitApi
    override suspend fun <T> runScope(
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = runScopes.runScopeImpl(context, null, null, events, block)

    @ExperimentalKaitApi
    override suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = runScopes.runScopeImpl(context, executionStore, runId, events, block)

    @ExperimentalKaitApi
    override suspend fun start(message: String, context: C, runId: String, conversationId: String?, owner: TurnOwner?): Turn {
        val turn = startTurn(message, conversationId, runId, owner, "start")
        return turnOf(turn, loop.run(message, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
    }

    @ExperimentalKaitApi
    override fun streamTurn(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = flow {
        val turn = startTurn(message, conversationId, runId, owner, "streamTurn")
        streamTurnOf(turn, message, conversationId, context)
    }

    @ExperimentalKaitApi
    override fun streamResume(runId: String, context: C, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> = flow {
        val turn = resumeTurn(runId, context, owner, decisions.toList(), "streamResume")
        val (message, conversationId) = turn.restoredInput()
        streamTurnOf(turn, message, conversationId, context)
    }

    /** Sends [turn]'s run as [TurnEvent.Progress] events, then the [Turn] it came to. */
    private suspend fun FlowCollector<TurnEvent>.streamTurnOf(turn: TurnSession, message: String, conversationId: String?, context: C) {
        var ended: Turn? = null
        streamRun(message, conversationId, context, { turn.durable.runId }, turn) { result -> ended = turnOf(turn, result) }
            .collect { event -> if (event !is AgentEvent.Completed) emit(turnProgress(event)) }
        emit(ended ?: throw IllegalStateException("The turn's run ended without a result."))
    }

    @ExperimentalKaitApi
    override suspend fun resume(runId: String, context: C, owner: TurnOwner?, vararg decisions: ApprovalDecision): Turn {
        val turn = resumeTurn(runId, context, owner, decisions.toList(), "resume")
        val (message, conversationId) = turn.restoredInput()
        return turnOf(turn, loop.run(message, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
    }

    /** The message and conversation the turn of [this] session was started with. */
    private fun TurnSession.restoredInput(): Pair<String, String?> = when (val checkpoint = restored) {
        is TurnCheckpoint.Started -> checkpoint.message to checkpoint.conversationId
        is TurnCheckpoint.Tools -> "" to checkpoint.conversationId
        null -> throw IllegalStateException("A resumed turn has the checkpoint it was resumed from.")
    }

    /**
     * Loads paused run [runId] of [owner], checks this agent can resume it, records [decisions], and returns its
     * session; nothing is recorded when a check fails. A run the store does not have and one of another owner get the
     * same `RunNotFound` conflict, before anything else is read from it.
     */
    private suspend fun resumeTurn(
        runId: String,
        context: C,
        owner: TurnOwner?,
        decisions: List<ApprovalDecision>,
        call: String,
    ): TurnSession {
        val (store, stored) = ownedRun(runId, owner, call)
        val durable = DurableRunState(store, runId, currentCoroutineContext())
        durable.version = stored.run.version
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state)
        requireSameTools(runId, checkpoint)
        requireSameHistory(runId, checkpoint)
        requireSettledBindings(runId, checkpoint, context, stored)
        val rejections = decide(store, runId, decisions)
        return TurnSession(durable, checkpoint, owner, rejections)
    }

    /**
     * The unfinished run [runId] of [owner] in the execution store: a run the store does not have and one of another
     * owner get the same `RunNotFound` conflict, before anything else is read from it, and a finished run `RunFinished`.
     */
    private suspend fun ownedRun(runId: String, owner: TurnOwner?, call: String): Pair<ExecutionStore, StoredRun> {
        require(runId.isNotBlank()) { "$call needs the run id that start returned in Turn.AwaitingApproval.runId." }
        val store = executionStore ?: throw noTurnStore(call)
        val stored = store.loadRun(runId)
        if (stored == null || TurnCheckpoint.ownerOf(stored.run.state) != owner) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        if (stored.run.status == RunStatus.Finished) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version)
        }
        return store to stored
    }

    @ExperimentalKaitApi
    override suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> {
        val (store, stored) = ownedRun(runId, owner, "pendingApprovals")
        return stillPending(runId, store, stored)
    }

    @ExperimentalKaitApi
    override suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> {
        val (store, _) = ownedRun(runId, owner, "decide")
        return stillPending(runId, store, recordDecisions(store, runId, decisions.toList()))
    }

    @ExperimentalKaitApi
    override suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> {
        val (store, stored) = visibleRun(runId, listOf(approvalId), approver, "pendingApprovalsFor")
        return stillPending(runId, store, stored).filter { accepted(stored, it.approvalId, approver) }
    }

    @ExperimentalKaitApi
    override suspend fun approvalByReference(reference: String): ApprovalRecord? {
        val store = executionStore ?: throw noTurnStore("approvalByReference")
        return store.approvalByReference(reference)
    }

    @ExperimentalKaitApi
    override suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> {
        require(decisions.isNotEmpty()) { "decideAsApprover needs at least one decision." }
        val approver = decisions.first().decidedBy
        require(decisions.all { it.decidedBy == approver }) {
            "decideAsApprover records the decisions of one decider; pass the decisions of each decider in its own call."
        }
        val (store, _) = visibleRun(runId, decisions.map { it.approvalId }, approver, "decideAsApprover")
        val after = recordDecisions(store, runId, decisions.toList())
        return stillPending(runId, store, after).filter { accepted(after, it.approvalId, approver) }
    }

    /**
     * The turn [runId] as an approver who is not its owner may see it: only when each of [approvalIds] is an approval of
     * the run that its tool's approver rule accepts [approver] for. A missing run, a missing approval and a refusal are
     * the same `RunNotFound`, before anything else is read, so a caller the rule refuses learns nothing; a finished run
     * is `RunFinished` after that check.
     */
    private suspend fun visibleRun(
        runId: String,
        approvalIds: List<String>,
        approver: String,
        call: String,
    ): Pair<ExecutionStore, StoredRun> {
        require(runId.isNotBlank()) { "$call needs the run id of the turn the approval belongs to." }
        require(approver.isNotBlank()) { "$call needs the principal of the person deciding, such as their user id." }
        val store = executionStore ?: throw noTurnStore(call)
        val stored = store.loadRun(runId)
        if (stored == null || TurnCheckpoint.ownerOf(stored.run.state) == null ||
            approvalIds.isEmpty() || !approvalIds.all { accepted(stored, it, approver) }
        ) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
        }
        if (stored.run.status == RunStatus.Finished) {
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished, actualVersion = stored.run.version)
        }
        return store to stored
    }

    /** True when [approvalId] is an approval of [stored] whose tool's approver rule accepts [approver]. */
    private suspend fun accepted(stored: StoredRun, approvalId: String, approver: String): Boolean {
        val approval = stored.approvals.firstOrNull { it.approvalId == approvalId } ?: return false
        val rule = toolsByName[approval.binding.toolName]?.approval ?: return false
        return rule.accepts(approval, approver)
    }

    /**
     * Records [decisions] for run [runId] with [decide]'s checks, then records each rejection's denial at once, and
     * returns the run as stored after.
     */
    private suspend fun recordDecisions(store: ExecutionStore, runId: String, decisions: List<ApprovalDecision>): StoredRun {
        decide(store, runId, decisions)
        // A rejection's message lives only in the memory of the call that got it, so its result is recorded now, as
        // the resumed turn would record it: a later resume, in any process, reads it back and runs nothing for it.
        for (decision in decisions) {
            if (decision.approved) continue
            val approval = store.loadApproval(runId, decision.approvalId) ?: continue
            if (approval.state != ApprovalState.Denied || approval.decidedBy != decision.decidedBy) continue
            val current = store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
            if (current.stepRecord(approval.binding.step) != null) continue
            store.failStep(
                runId, approval.binding.step,
                rejectedPayload(denialText(approval.approvalId, decision.message)), current.run.version,
            )
        }
        return store.loadRun(runId) ?: throw ExecutionConflictException(runId, ExecutionConflictReason.RunNotFound)
    }

    /**
     * The approvals the paused step of [stored] still waits for, in call order: for each call with a binding settled at
     * the pause and no result, its latest approval when it is pending, of that binding and not expired at the store's
     * time.
     */
    private suspend fun stillPending(runId: String, store: ExecutionStore, stored: StoredRun): List<PendingApproval> {
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state) as? TurnCheckpoint.Tools ?: return emptyList()
        val now = store.now()
        return checkpoint.bindings.toSortedMap().mapNotNull { (index, binding) ->
            if (index in checkpoint.results) return@mapNotNull null
            val call = checkpoint.calls.getOrNull(index) ?: return@mapNotNull null
            val approval = stored.approvals.lastOrNull { it.binding.step == binding.step } ?: return@mapNotNull null
            if (approval.state != ApprovalState.Pending || approval.binding != binding || !now.isBefore(approval.expiresAt)) {
                return@mapNotNull null
            }
            pendingApproval(approval.approvalId, call.id, call.name, call.arguments, approval.binding, approval.expiresAt)
                .withReference(store.approvalReference(runId, approval.approvalId))
        }
    }

    /**
     * Records [decisions] for run [runId] after checking them all: an approval the run does not have, a tool this agent
     * does not declare with requireApproval, a decider the tool's rule refuses, an expired approval or one decided
     * otherwise before refuses them all, and nothing is recorded. The same decision recorded before counts as applied.
     * A store refusal while recording them, when another decider or the clock got there first, leaves the ones before it
     * recorded and throws. Decisions never change the run's state or version. Returns the rejection messages, by approval.
     */
    private suspend fun decide(
        store: ExecutionStore,
        runId: String,
        decisions: List<ApprovalDecision>,
    ): Map<String, TurnCheckpoint.Rejection> {
        fun same(recorded: ApprovalRecord?, decision: ApprovalDecision, edit: JsonObject?): Boolean =
            recorded != null && recorded.decidedBy == decision.decidedBy && recorded.editedArguments == edit &&
                recorded.state == if (decision.approved) ApprovalState.Approved else ApprovalState.Denied
        val checked = decisions.map { decision ->
            val approval = store.loadApproval(runId, decision.approvalId) ?: throw KaitConfigurationException(
                "KAIT-E139",
                "Run '$runId' has no approval '${decision.approvalId}', so none of the decisions passed was recorded and " +
                    "nothing ran. Decide the approvals listed in Turn.AwaitingApproval.approvals of this run.",
            )
            val declared = toolsByName[approval.binding.toolName]?.approval ?: throw changedSetup(
                runId,
                "approval '${decision.approvalId}' is for tool '${approval.binding.toolName}', which this agent does " +
                    "not declare with requireApproval",
            )
            val edit = decision.arguments?.takeIf { canonicalArgumentsHash(it) != approval.binding.argumentsHash }
            if (edit != null) requireEditable(runId, approval, declared, edit)
            val refused = when {
                same(approval, decision, edit) -> null
                approval.state == ApprovalState.Expired -> ExecutionConflictReason.ApprovalExpired
                approval.state != ApprovalState.Pending -> ExecutionConflictReason.ApprovalDecided
                !declared.accepts(approval, decision.decidedBy) -> ExecutionConflictReason.ApproverRefused
                else -> null
            }
            if (refused != null) throw ExecutionConflictException(runId, refused, approvalId = decision.approvalId)
            Triple(decision, declared, edit)
        }
        for ((decision, declared, edit) in checked) {
            try {
                if (edit == null) {
                    store.decideApproval(runId, decision.approvalId, decision.approved, decision.decidedBy) { pending, by ->
                        declared.accepts(pending, by)
                    }
                } else {
                    val pending = store.loadApproval(runId, decision.approvalId)
                    if (pending?.state == ApprovalState.Pending && !declared.accepts(pending, decision.decidedBy)) {
                        throw ExecutionConflictException(runId, ExecutionConflictReason.ApproverRefused, approvalId = decision.approvalId)
                    }
                    store.approveWithArguments(runId, decision.approvalId, edit, decision.decidedBy)
                }
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.ApprovalDecided ||
                    !same(store.loadApproval(runId, decision.approvalId), decision, edit)
                ) {
                    throw e
                }
            }
        }
        return decisions.mapNotNull { decision ->
            decision.message?.let { decision.approvalId to TurnCheckpoint.Rejection(decision.decidedBy, it) }
        }.toMap()
    }

    /**
     * KAIT-E140 unless [approval]'s tool is declared editable and [arguments] decode as its input, checked before any
     * decision is recorded.
     */
    private fun requireEditable(runId: String, approval: ApprovalRecord, declared: ToolApproval<*, *>, arguments: JsonObject) {
        val name = approval.binding.toolName
        if (!declared.editable) {
            throw KaitConfigurationException(
                "KAIT-E140",
                "Approval '${approval.approvalId}' of run '$runId' is for tool '$name', which is not declared editable, " +
                    "so it cannot be approved with other arguments; none of the decisions passed was recorded and " +
                    "nothing ran. Approve the call as requested, reject it with a message saying what to change, or " +
                    "declare the tool with requireApproval(..., editable = true).",
            )
        }
        val error = inputError(toolsByName.getValue(name), arguments) ?: return
        throw KaitConfigurationException(
            "KAIT-E140",
            "The arguments given with approval '${approval.approvalId}' of run '$runId' are not an input of tool " +
                "'$name' ($error), so none of the decisions passed was recorded and nothing ran. Pass arguments " +
                "that match the tool's schema.",
        )
    }

    /** Creates run [runId] in the execution store for a new turn; a run id used before is a store conflict. */
    private suspend fun startTurn(
        message: String,
        conversationId: String?,
        runId: String,
        owner: TurnOwner?,
        call: String,
    ): TurnSession {
        require(runId.isNotBlank()) {
            "$call needs a non-blank runId: pass a stable id for the turn, such as one derived from the request, to resume it by."
        }
        val store = executionStore ?: throw noTurnStore(call)
        if (owner == null && toolsByName.values.any { it.approval != null }) {
            throw KaitConfigurationException(
                "KAIT-E222",
                "$call needs the turn's owner, because this agent has a tool declared with requireApproval, so " +
                    "nothing ran. Pass owner = TurnOwner(principal, tenant) built from the authenticated session (never " +
                    "from a request body); resume then continues the turn only for the same owner.",
            )
        }
        if (conversationId != null && checkpointer == null) {
            throw KaitConfigurationException(
                "KAIT-E210",
                "conversationId '$conversationId' was passed but no checkpointer is configured, so history would " +
                    "silently be lost. Set checkpointer = InMemoryCheckpointer() in createAgent { }, or pass " +
                    "conversationId = null for a stateless run.",
            )
        }
        val durable = DurableRunState(store, runId, currentCoroutineContext())
        durable.version = durable.store.saveRun(
            runId, RunStatus.Running, TurnCheckpoint.encode(TurnCheckpoint.Started(message, conversationId), owner),
            RunSnapshot.NO_VERSION,
        )
        return TurnSession(durable, null, owner)
    }

    /** KAIT-E221 unless every call of the paused step still without a result has its tool declared as at the pause. */
    private fun requireSameTools(runId: String, checkpoint: TurnCheckpoint) {
        if (checkpoint !is TurnCheckpoint.Tools) return
        for ((index, call) in checkpoint.calls.withIndex()) {
            if (index in checkpoint.results) continue
            val tool = toolsByName[call.name]
            if (declarationOf(tool) != checkpoint.declarations.getOrNull(index)) {
                throw changedSetup(
                    runId,
                    if (tool == null) {
                        "its call '${call.id}' is to tool '${call.name}', which this agent does not have"
                    } else {
                        "its call '${call.id}' is to tool '${call.name}', which this agent declares otherwise (its " +
                            "schema, whether it writes, or whether it needs a person's approval)"
                    },
                )
            }
        }
    }

    /**
     * KAIT-E221 unless this agent saves the paused turn's conversation as the agent that paused it did, and, under
     * compare-and-set, ConversationVersionConflictException (KAIT-E124) when the conversation moved on since the turn
     * loaded it: the turn could not save its history, so nothing is recorded and no tool runs.
     */
    private suspend fun requireSameHistory(runId: String, checkpoint: TurnCheckpoint) {
        val conversationId = (checkpoint as? TurnCheckpoint.Tools)?.conversationId ?: return
        val mode = historyMode(checkpointer)
        if (mode != checkpoint.conversationMode) {
            throw changedSetup(
                runId,
                "its conversation '$conversationId' was loaded with a ${checkpoint.conversationMode ?: "missing"} " +
                    "checkpointer, and this agent's checkpointer is ${mode ?: "missing"}",
            )
        }
        val versioned = (checkpointer?.versioning as? CheckpointVersioning.CompareAndSet)?.store ?: return
        val expected = checkpoint.conversationVersion
            ?: throw changedSetup(runId, "its conversation '$conversationId' was kept without the version a compare-and-set checkpointer needs")
        val actual = versioned.load(conversationId).version
        if (actual != expected) throw ConversationVersionConflictException(conversationId, expected, actual)
    }

    /**
     * ExecutionConflictException `ApprovalBindingMismatch` unless every call of the paused step that needs a person
     * derives, now, the binding settled at the pause: the step is refused before any decision is recorded or write runs.
     */
    private suspend fun requireSettledBindings(runId: String, checkpoint: TurnCheckpoint, context: C, stored: StoredRun) {
        if (checkpoint !is TurnCheckpoint.Tools) return
        for ((index, settled) in checkpoint.bindings) {
            if (index in checkpoint.results) continue
            val call = checkpoint.calls[index]
            val tool = toolsByName[call.name] ?: continue
            val now = bindingOf(runId, tool, call, context, checkpoint.step, index) ?: continue
            if (now != settled) {
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.ApprovalBindingMismatch, step = settled.step,
                    approvalId = stored.approvals.lastOrNull { it.binding.step == settled.step }?.approvalId,
                )
            }
        }
    }

    private fun turnOf(turn: TurnSession, result: AgentResult): Turn =
        turn.paused?.let { awaitingApproval(turn.durable.runId, it) } ?: completedTurn(result)

    private fun noTurnStore(call: String): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E220",
        "$call needs an execution store to keep a turn that pauses for a person, but this agent has none, so nothing " +
            "ran. Set executionStore = InMemoryExecutionStore() in createAgent { } for one process, or a " +
            "JdbcExecutionStore to resume in another.",
    )
}

/**
 * One streamed event on its way to the collector. A write's [AgentEvent.ToolStarted] carries [taken], completed once
 * the collector's emit returned, and its handler waits for it: a write the collector never saw start never starts.
 */
private class StreamDelivery(val event: AgentEvent, val taken: CompletableDeferred<Unit>?)
