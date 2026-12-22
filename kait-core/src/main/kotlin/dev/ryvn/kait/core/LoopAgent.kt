@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentCalls
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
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
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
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
    private val runStreams = RunStreams(loop, toolsByName)
    private val executionStore: ExecutionStore? = spec.executionStore
    private val turnApprovals = TurnApprovals(executionStore, toolsByName, ::inputError, ::pendingApproval)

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
    ): Flow<AgentEvent> = runStreams.streamRun(message, conversationId, context, newRunId = { java.util.UUID.randomUUID().toString() })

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
        return runStreams.streamRun(message, conversationId, context, newRunId = { runId })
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
        runStreams.streamRun(message, conversationId, context, { turn.durable.runId }, turn) { result -> ended = turnOf(turn, result) }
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
        val (store, stored) = turnApprovals.ownedRun(runId, owner, call)
        val durable = DurableRunState(store, runId, currentCoroutineContext())
        durable.version = stored.run.version
        val checkpoint = TurnCheckpoint.decode(runId, stored.run.state)
        requireSameTools(runId, checkpoint)
        requireSameHistory(runId, checkpoint)
        requireSettledBindings(runId, checkpoint, context, stored)
        val rejections = turnApprovals.decide(store, runId, decisions)
        return TurnSession(durable, checkpoint, owner, rejections)
    }

    @ExperimentalKaitApi
    override suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
        turnApprovals.pendingApprovals(runId, owner)

    @ExperimentalKaitApi
    override suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
        turnApprovals.decide(runId, owner, decisions)

    @ExperimentalKaitApi
    override suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
        turnApprovals.pendingApprovalsFor(runId, approvalId, approver)

    @ExperimentalKaitApi
    override suspend fun approvalByReference(reference: String): ApprovalRecord? = turnApprovals.approvalByReference(reference)

    @ExperimentalKaitApi
    override suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
        turnApprovals.decideAsApprover(runId, decisions)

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
}
