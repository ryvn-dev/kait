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
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.Tool
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UserInput
import java.io.InputStream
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

    /** The store this agent keeps its turns in; a child agent shares its parent's. */
    internal val executionStore: ExecutionStore? = spec.executionStore

    /** Where this agent keeps the bytes of files. */
    internal val files: AgentFiles = AgentFiles(spec.fileStore, executionStore)
    private val children: Map<String, LoopAgent<C>> = childAgentsOf(middleware, toolsByName, executionStore)

    /** How many child agents deep this agent's delegations go: 0 for an agent without child agents. */
    internal val height: Int = children.values.maxOfOrNull { it.height + 1 } ?: 0

    /** The last model step at which a turn of this agent can have delegated: -1 for an agent without child agents. */
    internal val lastDelegatingStep: Int = if (children.isEmpty()) -1 else spec.maxSteps - 1

    /** This agent's tools as declared, which a parent's link to a child run of it is bound to. */
    internal val declaredTools: Collection<Tool> get() = tools

    init {
        for ((name, child) in children) {
            if (!child.files.follow(files)) {
                throw KaitConfigurationException(
                    "KAIT-E216",
                    "Agent builder setting rejected: child agent '$name' sets no fileStore and is a child of two agents that keep " +
                        "their files in different stores. Set fileStore on the child agent, or give both parents the same one. The agent was not built.",
                )
            }
        }
        requireCappedTools(middleware, toolsByName.keys, readsOn = spec.maxToolOutputChars != null)
        requireStoreForBudgets(middleware, executionStore)
    }

    private val toolPipeline = ToolPipeline(
        spec, middleware,
        ApprovalAdmission({ admission, approval, now -> admitApproved(admission, approval, now) }, ::admitUnasked, ::limitClaims), files,
    )
    private val toolBatch = ToolBatch(toolPipeline, toolsByName, maxParallelTools, toolFailures)
    private val childCalls: ChildCalls<C>? =
        (executionStore as? RunLeases)?.takeIf { children.isNotEmpty() }?.let { store ->
            ChildCalls(
                children, store, toolPipeline, toolFailures, spec.maxProviderAttempts,
                middleware.filterIsInstance<BudgetMiddleware<*>>(),
            )
        }
    private val turnTools = TurnTools(
        toolPipeline, toolsByName, toolFailures, timeout, ::pendingApproval, { admission, earlier -> needsPerson(admission, earlier) },
        ::approvalReason, childCalls,
    )
    private val modelCaller = ModelCaller(spec, middleware, files)
    private val runScopes = RunScopes(spec, middleware, toolSpecs, toolsByName, toolPipeline, modelCaller, this, ::configurationIn)
    private val loop = RunLoop(spec, middleware, toolSpecs, toolsByName, toolPipeline, toolBatch, turnTools, modelCaller, ::failedRun, children.keys, files::runFinished)
    private val runStreams = RunStreams(loop, toolsByName)
    private val turnApprovals: TurnApprovals =
        TurnApprovals(executionStore, toolsByName, ::inputError, ::pendingApproval, ::approvalReason) { name -> children[name]?.turnApprovals }
    private val inputFiles = InputFileKeeper(files, FileLimits(spec))
    private val configuration: AgentConfiguration by lazy { AgentConfiguration(manifest()) }
    private val turnCalls = TurnCalls(executionStore, checkpointer, toolsByName, turnApprovals, children, loop::requireNotHeld) { configuration }

    /** The hash each turn of this agent keeps of the configuration it runs under. */
    internal val configurationHash: String get() = configuration.hash

    @ExperimentalKaitApi
    override fun manifest(): JsonObject = manifestIn(executionStore)

    /** The manifest of work of this agent that is kept in [store]: a run scope may be given another store than the agent's. */
    private fun manifestIn(store: ExecutionStore?): JsonObject =
        configurationOf(withMiddlewareLimits(spec.manifest(middleware), middleware), middleware, store, checkpointer, files.kind())

    private fun configurationIn(store: ExecutionStore): AgentConfiguration =
        if (store === executionStore) configuration else AgentConfiguration(manifestIn(store))

    override suspend fun invoke(
        message: String,
        context: C,
        conversationId: String?,
    ): AgentResult =
        loop.run(RunInput(message), conversationId, context, structured = null, emit = null)

    @ExperimentalKaitApi
    override suspend fun invoke(input: UserInput, context: C, conversationId: String?): AgentResult {
        val runId = newRunId()
        return loop.run(kept(input, runId, conversationId), conversationId, context, structured = null, emit = null, runIdOverride = runId)
    }

    @ExperimentalKaitApi
    override suspend fun <T> invokeStructuredOutput(
        message: String,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> = loop.invokeStructuredOutput(RunInput(message), context, output, conversationId)

    @ExperimentalKaitApi
    override suspend fun <T> invokeStructuredOutput(
        input: UserInput,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> {
        val runId = newRunId()
        return loop.invokeStructuredOutput(kept(input, runId, conversationId), context, output, conversationId, runId)
    }

    /** What new run [runId] starts with: the files of [input] checked and saved under it, after what refuses the run for its [conversationId]. */
    private suspend fun kept(input: UserInput, runId: String, conversationId: String?): RunInput {
        loop.requireHistory(conversationId)
        loop.requireNotHeld(conversationId)
        return try {
            inputFiles.save(runId, inputFiles.check(input))
        } catch (e: Throwable) {
            files.runFinished(runId)
            throw e
        }
    }

    private fun newRunId(): String = java.util.UUID.randomUUID().toString()

    override fun stream(
        message: String,
        context: C,
        conversationId: String?,
    ): Flow<AgentEvent> = runStreams.streamRun({ RunInput(message) }, conversationId, context, ::newRunId)

    @ExperimentalKaitApi
    override fun stream(input: UserInput, context: C, conversationId: String?): Flow<AgentEvent> =
        runStreams.streamRun({ runId -> kept(input, runId, conversationId) }, conversationId, context, ::newRunId)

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
        return runStreams.streamRun({ RunInput(message) }, conversationId, context, newRunId = { runId })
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
    override suspend fun start(message: String, context: C, runId: String, conversationId: String?, owner: TurnOwner?): Turn =
        start(UserInput(message), context, runId, conversationId, owner)

    @ExperimentalKaitApi
    override suspend fun start(input: UserInput, context: C, runId: String, conversationId: String?, owner: TurnOwner?): Turn {
        val store = turnCalls.checkStart(conversationId, runId, owner, "start")
        val checked = inputFiles.check(input)
        val leased = turnCalls.leasesNewTurns()
        return underNewLease(runId, leased) {
            val (turn, kept) = openTurn(store, checked, conversationId, runId, owner, leased)
            turnOf(turn, loop.run(kept, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
        }
    }

    /** Creates turn [runId] after the files of its message were saved under it: a run never names a file that is not there. */
    private suspend fun openTurn(
        store: ExecutionStore,
        checked: CheckedInput,
        conversationId: String?,
        runId: String,
        owner: TurnOwner?,
        leased: Boolean,
    ): Pair<TurnSession, RunInput> {
        // A run id that is taken is refused as the turn is created, and nothing is saved under another run's id.
        val taken = checked.files.isNotEmpty() && store.loadRun(runId) != null
        val input = if (taken) RunInput(checked.text) else inputFiles.save(runId, checked)
        return turnCalls.openTurn(store, input, conversationId, runId, owner, TurnLineage(leased, null)) to input
    }

    @ExperimentalKaitApi
    override fun streamTurn(
        message: String,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = streamTurn(UserInput(message), context, runId, conversationId, owner)

    @ExperimentalKaitApi
    override fun streamTurn(
        input: UserInput,
        context: C,
        runId: String,
        conversationId: String?,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = flow {
        val store = turnCalls.checkStart(conversationId, runId, owner, "streamTurn")
        val checked = inputFiles.check(input)
        val leased = turnCalls.leasesNewTurns()
        val turn = StreamedTurn({ body -> underNewLease(runId, leased, body) }) {
            openTurn(store, checked, conversationId, runId, owner, leased).let { (session, kept) -> session to (kept to conversationId) }
        }
        streamTurnOf(runId, turn, context)
    }

    @ExperimentalKaitApi
    override fun streamResume(runId: String, context: C, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> = flow {
        val owned = turnCalls.ownedTurn(runId, owner, "streamResume")
        val turn = StreamedTurn({ body -> underLease(runId, owned.leased, body) }) {
            turnCalls.resumeTurn(owned, runId, context, owner, decisions.toList(), "streamResume").let { it to it.restoredInput() }
        }
        streamTurnOf(runId, turn, context)
    }

    /** Sends [turn]'s run as [TurnEvent.Progress] events, then the [Turn] it came to. */
    private suspend fun FlowCollector<TurnEvent>.streamTurnOf(runId: String, turn: StreamedTurn, context: C) {
        var ended: Turn? = null
        runStreams.streamRun({ RunInput("") }, null, context, { runId }, turn) { result ->
            ended = turnOf(turn.session ?: throw IllegalStateException("A turn's run ended before it was opened."), result)
        }
            .collect { event -> if (event !is AgentEvent.Completed) emit(turnProgress(event)) }
        emit(ended ?: throw IllegalStateException("The turn's run ended without a result."))
    }

    @ExperimentalKaitApi
    override suspend fun resume(runId: String, context: C, owner: TurnOwner?, vararg decisions: ApprovalDecision): Turn {
        val owned = turnCalls.ownedTurn(runId, owner, "resume")
        return underLease(runId, owned.leased) {
            val turn = turnCalls.resumeTurn(owned, runId, context, owner, decisions.toList(), "resume")
            val (input, conversationId) = turn.restoredInput()
            turnOf(turn, loop.run(input, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
        }
    }

    /**
     * As [underLease], for a turn that is new. The lease of a finished run is refused as `RunNotFound` once the store
     * dropped the run, and what a caller who starts a turn needs to hear is that the id was used.
     */
    private suspend fun <T> underNewLease(runId: String, leased: Boolean, block: suspend () -> T): T {
        var held = false
        return try {
            underLease(runId, leased) {
                held = true
                block()
            }
        } catch (e: ExecutionConflictException) {
            if (held || e.reason != ExecutionConflictReason.RunNotFound) throw e
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished).also { it.addSuppressed(e) }
        }
    }

    /**
     * Runs [block] under the lease of turn [runId] when it is [leased]: only this worker then changes the run and its
     * child runs until the block returns.
     */
    private suspend fun <T> underLease(runId: String, leased: Boolean, block: suspend () -> T): T {
        val store = executionStore
        return if (leased && store is RunLeases) store.withRunLease(runId) { block() } else block()
    }

    /** Creates child run [childId] in [store] under its lease, started with [message] and placed by [lineage]. */
    internal suspend fun openChild(store: RunLeases, childId: String, message: String, owner: TurnOwner?, lineage: TurnLineage): TurnSession =
        turnCalls.openTurn(store, RunInput(message), null, childId, owner, lineage)

    /** Loads child run [childId], as [stored] holds it, to continue under its lease; see [TurnCalls.reopenChild]. */
    internal suspend fun reopenChild(
        store: RunLeases,
        parentId: String,
        childId: String,
        stored: StoredRun,
        expected: ChildLink,
        owner: TurnOwner?,
        context: C,
    ): TurnSession = turnCalls.reopenChild(store, parentId, childId, stored, expected, owner, context)

    /** KAIT-E221 unless this agent can continue child run [childId], as [stored] holds it, and every run below it. */
    internal suspend fun requireResumable(store: ExecutionStore, childId: String, stored: StoredRun, owner: TurnOwner?, context: C) =
        turnCalls.requireResumable(store, childId, stored, owner, context)

    /**
     * Runs child [session], a new one with [message] or one it continues, as a turn without a conversation; its events
     * go where the session says, without a `Completed`: the parent's stream ends with the root's turn alone.
     */
    internal suspend fun runChild(session: TurnSession, message: String, context: C): AgentResult {
        val input = if (session.restored == null) RunInput(message) else session.restoredInput().first
        val runId = session.durable.runId
        val emit = session.childEvents?.of(runId, toolsByName)
        return loop.run(input, null, context, structured = null, emit = emit, runIdOverride = runId, turn = session)
    }

    @ExperimentalKaitApi
    override suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
        turnApprovals.pendingApprovals(runId, owner)

    @ExperimentalKaitApi
    override suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
        turnApprovals.decide(runId, owner, decisions)

    @ExperimentalKaitApi
    override suspend fun requestStop(runId: String, owner: TurnOwner?, by: String, reason: String?, resumable: Boolean): StopRequest =
        turnApprovals.requestStop(runId, owner, by, reason, resumable)

    @ExperimentalKaitApi
    override suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
        turnApprovals.pendingApprovalsFor(runId, approvalId, approver)

    @ExperimentalKaitApi
    override suspend fun approvalByReference(reference: String): ApprovalRecord? = turnApprovals.approvalByReference(reference)

    @ExperimentalKaitApi
    override suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
        turnApprovals.decideAsApprover(runId, decisions)

    @ExperimentalKaitApi
    override suspend fun openFile(runId: String, id: String, owner: TurnOwner?): InputStream? {
        val store = files.storeOrNull() ?: return null
        if (!isFileId(id) || !isPlainRunId(runId)) return null
        val stored = executionStore?.loadRun(runId)
        // A run the execution store does not hold has no owner on record: its id is all that guards it.
        if (stored == null) return if (owner == null) store.open(runId, id) else null
        if (childOnly(runId, stored)) return null
        val startedFor = TurnCheckpoint.ownerOf(stored.run.state)
        if (startedFor != null && owner == null) {
            throw KaitConfigurationException(
                "KAIT-E222",
                "openFile needs the owner of run '$runId', which was started for one, so no file was opened. Pass owner = " +
                    "TurnOwner(principal, tenant) built from the authenticated session (never from a request body).",
            )
        }
        if (startedFor != owner) return null
        return store.open(runId, id) ?: openBelow(store, runId, id, depth = 1)
    }

    /** The most model steps a turn of this agent, or of an agent below it, can have delegated at. */
    private val delegatingSteps: Int by lazy { maxOf(lastDelegatingStep, children.values.maxOfOrNull { it.delegatingSteps } ?: -1) }

    /**
     * File [id] of a child run below run [runId]: a file a child agent's tool kept is under the child's run, whose id
     * follows from the place of the call that delegated to it. Null when no run below has it.
     */
    private suspend fun openBelow(store: FileStore, runId: String, id: String, depth: Int): InputStream? {
        val runs = executionStore ?: return null
        if (children.isEmpty() || depth > MAX_CHILD_DEPTH) return null
        for (step in 0..delegatingSteps) {
            val childId = childRunId(runId, step, 0)
            if (runs.loadRun(childId) == null) continue
            (store.open(childId, id) ?: openBelow(store, childId, id, depth + 1))?.let { return it }
        }
        return null
    }

    /** What [turn] came to, whose run returned [result]. */
    internal fun turnOf(turn: TurnSession, result: AgentResult): Turn =
        turn.stopped?.let { stoppedAt(turn.durable.runId, it) }
            ?: turn.paused?.let { waitingAt(turn.durable.runId, it) } ?: completedWith(result)

    internal fun stoppedAt(runId: String, request: StopRequest): Turn = stoppedTurn(runId, request)

    internal fun waitingAt(runId: String, approvals: List<PendingApproval>): Turn = awaitingApproval(runId, approvals)

    internal fun completedWith(result: AgentResult): Turn = completedTurn(result)

    /** The approvals that open turn [stored] of this agent still waits for. */
    internal suspend fun pendingIn(store: ExecutionStore, stored: StoredRun): List<PendingApproval> =
        turnApprovals.stillPending(stored.run.runId, store, stored)
}
