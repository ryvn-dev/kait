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
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.Tool
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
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
    private val turnCalls = TurnCalls<C>(executionStore, checkpointer, toolsByName, turnApprovals)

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
        val turn = turnCalls.startTurn(message, conversationId, runId, owner, "start")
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
        val turn = turnCalls.startTurn(message, conversationId, runId, owner, "streamTurn")
        streamTurnOf(turn, message, conversationId, context)
    }

    @ExperimentalKaitApi
    override fun streamResume(runId: String, context: C, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> = flow {
        val turn = turnCalls.resumeTurn(runId, context, owner, decisions.toList(), "streamResume")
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
        val turn = turnCalls.resumeTurn(runId, context, owner, decisions.toList(), "resume")
        val (message, conversationId) = turn.restoredInput()
        return turnOf(turn, loop.run(message, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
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

    private fun turnOf(turn: TurnSession, result: AgentResult): Turn =
        turn.paused?.let { awaitingApproval(turn.durable.runId, it) } ?: completedTurn(result)
}
