@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@KaitDsl
/**
 * Receiver of every `createAgent { }` block, in kait-core and on an [AgentRuntime]; what it collects becomes an
 * [AgentSpec]. Set [model] and options, then the block returns an agent. The settings are checked when the block
 * returns: a missing model, a step, parallel or provider-attempt limit below 1, a negative retry, repair or reask
 * count, a timeout that is not positive, or two tools with one name throws [KaitConfigurationException] KAIT-E216
 * and no agent is built; a blank or repeated restriction name, or a second tool with a registered name, throws it
 * as soon as it is added.
 */
public class AgentBuilder<C> internal constructor() {
    /** The chat model used for every model call; required, building without it fails with KAIT-E216. */
    public var model: ChatModel? = null

    /** Static system prompt, sent first on every model call; null (default) sends none. */
    public var systemPrompt: String? = null

    internal var dynamicSystemPrompt:
        (suspend (C, AgentState) -> String?)? = null

    /**
     * Computed system prompt, called before every model call with the run context and state. It is sent after the
     * static [systemPrompt] when both are set; a null or blank result sends nothing. A second call replaces the block.
     */
    public fun systemPrompt(block: suspend (C, AgentState) -> String?) {
        dynamicSystemPrompt = block
    }

    /** Conversation history store keyed by conversationId; null (default) keeps no history. */
    public var checkpointer: Checkpointer? = null

    /** Maximum model rounds per run; default 8, exceeding it throws [MaxStepsExceededException]. */
    public var maxSteps: Int = 8

    /** Maximum read or parallel-write tool calls executed concurrently; default 8. Writes run serially unless declared parallel. */
    public var maxParallelTools: Int = 8

    /** Whole-run timeout including repair; default 120 seconds, null disables it. */
    public var timeout: Duration? = 120.seconds

    /** Per-provider-attempt timeout; default null, so only the run timeout bounds a call. */
    public var modelCallTimeout: Duration? = null

    /**
     * Retries of one model call on retryable provider failures, after its first attempt; default 3, so one call makes
     * at most 4 attempts.
     */
    public var maxRetries: Int = 3

    /**
     * Cap on provider attempts across the whole run, retries and [KaitRun.callModel] calls included; default 64.
     * Reaching it throws [LimitExceededException] even when [maxRetries] would allow another attempt.
     */
    public var maxProviderAttempts: Int = 64

    /** Sampling temperature passed to the model; default null leaves the provider default. */
    public var temperature: Double? = null

    /** When true a tool failure throws instead of returning error feedback; default false. */
    public var throwOnToolError: Boolean = false

    /**
     * Experimental: the text the model reads for a tool call that failed, from the tool's name and the failure; null,
     * the default, gives a [ToolException]'s own message, written for the model or naming the arguments' problem, and
     * for any other failure a fixed text with the tool's name and KAIT-E104, never the exception's message. Denials,
     * unknown outcomes and timeouts keep their own texts. Return text that is safe to send to the model provider.
     */
    @ExperimentalKaitApi
    public var toolErrorText: ((toolName: String, error: Throwable) -> String)? = null

    /** Repair turns allowed for invalid structured output; default 1. */
    public var structuredRepairAttempts: Int = 1

    @ExperimentalKaitApi
    /** Experimental: maximum [ModelTurn.reask] rejections per run; default 2. */
    public var maxReasks: Int = 2

    @ExperimentalKaitApi
    /** Experimental: hold streamed text until afterModel accepts it; default false. */
    public var streamOnlyAcceptedText: Boolean = false

    /** Bound on afterAgent cleanup hooks; default 10 seconds, null disables it. */
    public var cleanupTimeout: Duration? = 10.seconds

    /**
     * Experimental: where [Agent.start] and [Agent.resume] keep a turn that pauses for a person, its approvals and the
     * record of each write it runs; null by default. An agent with a tool declared with `requireApproval` needs one,
     * and building it without one throws KAIT-E216.
     */
    @ExperimentalKaitApi
    public var executionStore: ExecutionStore? = null

    @ExperimentalKaitApi
    /** Experimental and no longer read: approval expiry is checked at the execution store's time, [ExecutionStore.now]. */
    @Deprecated("Not read: approval expiry is checked at the execution store's time. Give the store the clock instead.")
    public var clock: Clock = Clock.systemUTC()

    internal val toolsBuilder = ToolsBuilder<C>()
    internal val middlewareBuilder = MiddlewareBuilder<C>()
    internal val restrictions: MutableList<ToolRestriction<C>> = mutableListOf()

    /**
     * Adds an agent-wide veto check, run after the tool's own allow check and before wrapToolCall middleware, on the
     * tool calls this agent runs: its loop (`invoke`, `stream`), its run scope's tool port and `callAfterApproval`.
     * Calls that do not go through the agent skip it: a port from `asUnmanagedPort`, [ManagedTool] and so the
     * adapters built on it (kait-mcp's `Server.kaitTools`), and [Tool.admit]. A blank or repeated [name] throws
     * [KaitConfigurationException] KAIT-E216.
     */
    public fun restrictTools(
        name: String,
        restrict: suspend (ToolCallRequest, C) -> ToolDecision,
    ) {
        if (name.isBlank()) {
            invalidSetting("a restriction name must not be blank; pass a name such as \"tenant-scope\".")
        }
        if (restrictions.any { it.name == name }) {
            invalidSetting("two restrictions are named '$name'; give each restrictTools rule a unique name.")
        }
        restrictions += ToolRestriction(name, restrict)
    }

    /** Adds tools offered to the model; an agent with no `tools { }` block offers none. */
    public fun tools(block: ToolsBuilder<C>.() -> Unit) {
        toolsBuilder.block()
    }

    /** Registers middleware hooks around the run, model calls, and tool calls. */
    public fun middleware(block: MiddlewareBuilder<C>.() -> Unit) {
        middlewareBuilder.block()
    }

    internal fun spec(): AgentSpec<C> {
        val model = model ?: invalidSetting("createAgent requires a model: set model = ... in the builder.")
        if (maxSteps <= 0) invalidSetting("maxSteps must be positive, but was $maxSteps.")
        if (maxParallelTools <= 0) invalidSetting("maxParallelTools must be positive, but was $maxParallelTools.")
        if (structuredRepairAttempts < 0) {
            invalidSetting("structuredRepairAttempts must not be negative, but was $structuredRepairAttempts.")
        }
        if (maxReasks < 0) invalidSetting("maxReasks must not be negative, but was $maxReasks.")
        if (maxRetries < 0) invalidSetting("maxRetries must not be negative, but was $maxRetries; pass 0 to turn retries off.")
        if (maxProviderAttempts <= 0) {
            invalidSetting("maxProviderAttempts must be positive, but was $maxProviderAttempts.")
        }
        requirePositiveOrNull("timeout", timeout)
        requirePositiveOrNull("modelCallTimeout", modelCallTimeout)
        requirePositiveOrNull("cleanupTimeout", cleanupTimeout)
        val middleware = middlewareBuilder.middleware.toList()
        val tools = toolsBuilder.tools + middleware.flatMap { it.tools }
        val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        if (duplicates.isNotEmpty()) invalidSetting("Duplicate tool names: ${duplicates.joinToString()}.")
        val needsPerson = tools.filter { it.approval != null }.map { it.name }
        if (needsPerson.isNotEmpty() && executionStore == null) {
            invalidSetting(
                "tool ${needsPerson.joinToString { "'$it'" }} needs a person's approval but no executionStore is set, so a " +
                    "paused turn could not be kept. Set executionStore = InMemoryExecutionStore() for one process, or " +
                    "a JdbcExecutionStore to resume in another.",
            )
        }
        return AgentSpec(
            model = model,
            systemPrompt = systemPrompt,
            dynamicSystemPrompt = dynamicSystemPrompt,
            tools = tools,
            middleware = middleware,
            restrictions = restrictions.toList(),
            checkpointer = checkpointer,
            maxSteps = maxSteps,
            maxParallelTools = maxParallelTools,
            timeout = timeout,
            modelCallTimeout = modelCallTimeout,
            maxRetries = maxRetries,
            maxProviderAttempts = maxProviderAttempts,
            temperature = temperature,
            throwOnToolError = throwOnToolError,
            toolErrorText = toolErrorText ?: ::defaultToolErrorText,
            structuredRepairAttempts = structuredRepairAttempts,
            maxReasks = maxReasks,
            streamOnlyAcceptedText = streamOnlyAcceptedText,
            cleanupTimeout = cleanupTimeout,
            clock = @Suppress("DEPRECATION") clock,
            executionStore = executionStore,
        )
    }

    private fun requirePositiveOrNull(name: String, value: Duration?) {
        if (value != null && !value.isPositive()) invalidSetting("$name must be positive or null, but was $value.")
    }

    private fun invalidSetting(problem: String): Nothing =
        throw KaitConfigurationException("KAIT-E216", "Agent builder setting rejected: $problem The agent was not built.")
}

/** Experimental: everything a runtime needs to build an agent, as collected by [AgentBuilder]. */
@ExperimentalKaitApi
public class AgentSpec<C> internal constructor(
    /** The chat model used for every model call. */
    public val model: ChatModel,
    /** Static system prompt, or null. */
    public val systemPrompt: String?,
    /** Computed system prompt from `systemPrompt { }`, sent after [systemPrompt]; or null. */
    public val dynamicSystemPrompt: (suspend (C, AgentState) -> String?)?,
    /** Builder tools followed by middleware tools; names are unique. */
    public val tools: List<Tool>,
    /** Middleware registered in the builder, in order; the runtime may add its own. */
    public val middleware: List<AgentMiddleware<C>>,
    /** Agent-wide tool restrictions, in order. */
    public val restrictions: List<ToolRestriction<C>>,
    /** Conversation history store, or null. */
    public val checkpointer: Checkpointer?,
    /** Maximum model rounds per run. */
    public val maxSteps: Int,
    /** Maximum tool calls executed concurrently. */
    public val maxParallelTools: Int,
    /** Whole-run timeout, or null. */
    public val timeout: Duration?,
    /** Per-provider-attempt timeout, or null. */
    public val modelCallTimeout: Duration?,
    /** Retries of one model call on retryable provider failures, after its first attempt. */
    public val maxRetries: Int,
    /** Cap on provider attempts across the whole run, retries included. */
    public val maxProviderAttempts: Int,
    /** Sampling temperature, or null for the provider default. */
    public val temperature: Double?,
    /** When true a tool failure throws instead of returning error feedback. */
    public val throwOnToolError: Boolean,
    /** Experimental: the text the model reads for a tool call that failed; see [AgentBuilder.toolErrorText]. */
    @ExperimentalKaitApi
    public val toolErrorText: (toolName: String, error: Throwable) -> String,
    /** Repair turns allowed for invalid structured output. */
    public val structuredRepairAttempts: Int,
    /** Experimental: maximum [ModelTurn.reask] rejections per run. */
    public val maxReasks: Int,
    /** Experimental: hold streamed text until afterModel accepts it. */
    public val streamOnlyAcceptedText: Boolean,
    /** Bound on afterAgent cleanup hooks, or null. */
    public val cleanupTimeout: Duration?,
    /** Experimental and no longer read: approval expiry is checked at the execution store's time, [ExecutionStore.now]. */
    @Deprecated("Not read: approval expiry is checked at the execution store's time. Give the store the clock instead.")
    public val clock: Clock,
    /** Experimental: where turns that pause for a person are kept, or null. */
    @ExperimentalKaitApi
    public val executionStore: ExecutionStore?,
) {
    /** Experimental: versioned manifest; pass the [middleware] the runtime actually runs. */
    @ExperimentalKaitApi
    public fun manifest(middleware: List<AgentMiddleware<C>> = this.middleware): JsonObject = agentManifest(
        providerKind = model.providerKind,
        tools = tools,
        middleware = middleware,
        maxSteps = maxSteps,
        maxParallelTools = maxParallelTools,
        timeout = timeout,
        maxProviderAttempts = maxProviderAttempts,
        structuredRepairAttempts = structuredRepairAttempts,
        cleanupTimeout = cleanupTimeout,
        throwOnToolError = throwOnToolError,
        restrictions = restrictions.map { it.name },
        retries = maxRetries,
        modelCallTimeout = modelCallTimeout,
    )
}

/** Experimental: builds agents from an [AgentSpec]; pass one to [createAgent]. */
@ExperimentalKaitApi
public interface AgentRuntime {
    /** Short name of this runtime. */
    public val name: String

    /** Builds an agent; throws [KaitConfigurationException] for a spec feature this runtime cannot honour. */
    public fun <C> agent(spec: AgentSpec<C>): Agent<C>
}

/** Experimental: builds an agent on [runtime] from the builder block, with no typed context; a model is required. */
@ExperimentalKaitApi
public fun createAgent(runtime: AgentRuntime, block: AgentBuilder<Unit>.() -> Unit): SimpleAgent =
    SimpleAgent(runtime.agent(AgentBuilder<Unit>().apply(block).spec()))

/** Experimental: builds an agent on [runtime] from the builder block, with typed per-run context [C]; a model is required. */
@ExperimentalKaitApi
@JvmName("createAgentWithContext")
public fun <C> createAgent(runtime: AgentRuntime, block: AgentBuilder<C>.() -> Unit): Agent<C> =
    runtime.agent(AgentBuilder<C>().apply(block).spec())

/** A shareable agent with typed per-run context [C]; safe for concurrent invokes. */
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class Agent<C> {
    @ExperimentalKaitApi
    /** Experimental: returns the versioned agent manifest as JSON. */
    public abstract fun manifest(): JsonObject

    @ExperimentalKaitApi
    /** Experimental: returns the versioned agent manifest as a JSON string. */
    public fun manifestJson(): String =
        manifestPrinter.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            manifest(),
        )
    /**
     * Runs one turn in [conversationId] (null, the default, keeps no history) with per-run [context] and returns the
     * final result; failures throw [KaitException] subtypes. The context has no default, so a call without history
     * names it: `invoke(message, context = ctx)`.
     */
    public abstract suspend fun invoke(
        message: String,
        conversationId: String? = null,
        context: C,
    ): AgentResult

    @OptIn(ExperimentalSerializationApi::class)
    @JvmName("invokeStructuredValue")
    /**
     * Runs one turn in [conversationId] (null, the default, keeps no history) and returns the final reply parsed as
     * [T]. The model is asked for JSON matching the schema of [T]; a reply that fails to parse, breaks the schema, or
     * gets a message back from [validator] is repaired up to `structuredRepairAttempts` times, then throws
     * [StructuredOutputException].
     */
    public suspend inline fun <reified T> invoke(
        message: String,
        conversationId: String? = null,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): T = invokeStructuredValue(message, conversationId, context, serializer<T>(), validator).value

    @OptIn(ExperimentalSerializationApi::class)
    /** Runs one turn in [conversationId] (null, the default, keeps no history) and returns the parsed value with usage and run id. */
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        conversationId: String? = null,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> =
        invokeStructuredValue(message, conversationId, context, serializer<T>(), validator)

    /**
     * Not for direct use: the stable inline [invoke] and [invokeStructured] call it, so their callers' bytecode refers
     * only to this stable member and not to the experimental [StructuredOutput] or [invokeStructuredOutput].
     */
    @PublishedApi
    @OptIn(ExperimentalKaitApi::class)
    internal suspend fun <T> invokeStructuredValue(
        message: String,
        conversationId: String?,
        context: C,
        serializer: KSerializer<T>,
        validator: (T) -> String?,
    ): StructuredResult<T> =
        invokeStructuredOutput(message, conversationId, context, StructuredOutput(serializer, validator))

    /** Experimental: runs one turn whose final reply must pass [output]; returns the value with usage and run id. */
    @ExperimentalKaitApi
    public abstract suspend fun <T> invokeStructuredOutput(
        message: String,
        conversationId: String?,
        context: C,
        output: StructuredOutput<T>,
    ): StructuredResult<T>

    /**
     * Streams one run in [conversationId] (null, the default, keeps no history) as [AgentEvent]s: tokens and tool events
     * from every model call, ending with [AgentEvent.Completed], or a thrown [KaitException] subtype. The flow is cold;
     * each collection starts a run. As with [invoke], a call without history names the context: `stream(message,
     * context = ctx)`. Cancelling the collection cancels the run and delivers no further event, so a tool call still
     * running has an [AgentEvent.ToolStarted] without its [AgentEvent.ToolFinished]: treat such a write as `Unknown`.
     * A write tool's handler starts only after the coroutine collecting this flow took its [AgentEvent.ToolStarted]
     * (its emit returned), so a write the collector got no `ToolStarted` for never started; read tools are not waited
     * for, and an operator that buffers before your code (`buffer`, `flowOn`) is the collector this wait sees.
     */
    public abstract fun stream(
        message: String,
        conversationId: String? = null,
        context: C,
    ): Flow<AgentEvent>

    /**
     * Experimental: streams one run under the caller's [runId]; collect it once, since collecting again starts another
     * run with the same id. The default renames only the events of [stream], stamping a copy of each with [runId] and
     * a sequence counted from 0 in emission order; a runtime overrides it so that its run scope, tools and listeners
     * see [runId] too, as the built-in runtime does.
     */
    @ExperimentalKaitApi
    public open fun stream(
        message: String,
        conversationId: String?,
        context: C,
        runId: String,
    ): Flow<AgentEvent> {
        require(runId.isNotBlank()) {
            "stream needs a non-blank runId: pass a stable id for the run, such as one derived from the request's intent."
        }
        return flow {
            var sequence = 0L
            stream(message, conversationId, context).collect { emit(it.stamped(runId, sequence++)) }
        }
    }

    /**
     * Experimental: runs [block] as plain Kotlin over managed operations, as one run for the agent's middleware; see
     * [KaitRunScope]. This is the extraction seam strategies share with the built-in loop.
     *
     * [events], when set, receives the scope's [AgentEvent]s inline, one at a time: [AgentEvent.ToolStarted] and
     * [AgentEvent.ToolFinished] for each [KaitRunScope.tools] call, and [AgentEvent.Token] for each text delta of a
     * [ModelPort.stream] call ([ModelPort.complete] sends none). They carry the run id of the scope opened here, child
     * scopes included, and one gapless sequence from 0, as [stream] does. No terminal event is sent: the scope's
     * return or throw ends it. Nested runs, [KaitRunScope.callAfterApproval] and [KaitRun.callModel] send nothing. An
     * exception [events] throws fails the port call that sent the event.
     */
    @ExperimentalKaitApi
    public abstract suspend fun <T> runScope(
        context: C,
        events: (suspend (AgentEvent) -> Unit)? = null,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /**
     * Experimental: run scope backed by [executionStore] under the stable
     * [runId], so [KaitRunScope.durableStep] can resume across processes; [events] as in the overload above.
     * Its tool port refuses a write tool declared with [RepeatIsNewWrite] when called outside a durable step
     * (KAIT-E218), since a resumed run could reuse its `runId:step:index` key for a different write.
     */
    @ExperimentalKaitApi
    public abstract suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: C,
        events: (suspend (AgentEvent) -> Unit)? = null,
        block: suspend KaitRunScope<C>.() -> T,
    ): T

    /**
     * Experimental: runs one turn as [invoke] does, under the stable [runId], and returns [Turn.Completed] with the
     * result `invoke` would return, or [Turn.AwaitingApproval] when a model step calls a write tool declared with
     * `requireApproval`. Then that step's reads run, none of its writes runs, and every approval it needs is
     * requested and listed; [resume] continues the turn, in this process or another one with the same execution
     * store, for the same [owner]. Needs the agent's execution store (KAIT-E220 without one), and an [owner] when the
     * agent has a tool declared with `requireApproval` (KAIT-E222 without one); a [runId] already used throws
     * ExecutionConflictException (KAIT-E126). Kait does not authenticate anyone: [owner] must come from the
     * application's authenticated context. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun start(
        message: String,
        conversationId: String? = null,
        context: C,
        runId: String,
        owner: TurnOwner? = null,
    ): Turn = throw turnsNotSupported("start")

    /**
     * Experimental: continues the paused turn [runId] of [owner] after recording [decisions] in the execution store,
     * each final and checked by the tool's approver rule (ExecutionConflictException otherwise). A run the store does
     * not have, or one started for another owner, throws ExecutionConflictException with reason `RunNotFound`, the same
     * for both. While an approval of the paused
     * step is still pending, nothing runs and the turn is [Turn.AwaitingApproval] again. Otherwise the step's writes run
     * in call order, after its reads: each approved one starts once (its attempts follow the tool's retry policy), a
     * rejected one returns its rejection message to the model, an expired one its expiry, and the turn goes on as
     * [start] does. A write whose start was recorded but not its end is never run
     * again: while its owner's lease is live the call throws ExecutionConflictException with reason `StepRunning`,
     * after it `StepOutcomeUnknown`. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun resume(
        runId: String,
        context: C,
        owner: TurnOwner?,
        vararg decisions: ApprovalDecision,
    ): Turn = throw turnsNotSupported("resume")

    /**
     * Experimental: the streaming form of [start]: the run's events as [TurnEvent.Progress], then one [Turn], the last
     * item, instead of `AgentEvent.Completed`. A write tool's handler starts only after the collector took its
     * `ToolStarted`, as in [stream]. The default implementation throws KAIT-E219 when collected.
     */
    @ExperimentalKaitApi
    public open fun streamTurn(
        message: String,
        conversationId: String? = null,
        context: C,
        runId: String,
        owner: TurnOwner? = null,
    ): Flow<TurnEvent> = flow { throw turnsNotSupported("streamTurn") }

    /**
     * Experimental: the streaming form of [resume]: records [decisions] as [resume] does when collected, then sends the
     * resumed run's events as [TurnEvent.Progress] and one [Turn], the last item. Collect it once: collecting it again
     * resumes again. The default implementation throws KAIT-E219 when collected.
     */
    @ExperimentalKaitApi
    public open fun streamResume(
        runId: String,
        context: C,
        owner: TurnOwner?,
        vararg decisions: ApprovalDecision,
    ): Flow<TurnEvent> = flow { throw turnsNotSupported("streamResume") }

    /**
     * Experimental: the approvals the paused turn [runId] of [owner] still waits for, in call order: pending ones that
     * have not expired on the execution store's time, each with the call's arguments. It reads only and writes nothing.
     * A run the store does not have, or one started for another owner, throws ExecutionConflictException with reason
     * `RunNotFound`, the same for both; a finished run `RunFinished`. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
        throw turnsNotSupported("pendingApprovals")

    /**
     * Experimental: records [decisions] for the paused turn [runId] of [owner] as [resume] does, with the same checks,
     * and returns the approvals it still waits for, as [pendingApprovals] does; it runs nothing and does not continue
     * the turn. An approval only moves the approval's state. A rejection also records the call's result at once, the
     * rejection with its message, so the message reaches the model when the turn is resumed later, in this process or
     * another one; that record moves the run's version. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
        throw turnsNotSupported("decide")

    /**
     * Experimental: the pending approvals of the paused turn [runId] that the tool's approver rule accepts [approver]
     * for, each with the call's arguments, for a person who is not the turn's owner. The turn is addressed by its run
     * id and [approvalId], one of its approvals, so a caller who knows neither cannot find it. The approver rule is
     * the only check: a run the store does not have, an approval id it does not have, and an [approver] the rule
     * accepts for none of that run's approvals throw ExecutionConflictException with reason `RunNotFound`, the same
     * for all three; a finished run such an approver may see throws `RunFinished`. Without a rule anyone may see it,
     * as anyone may decide. It writes nothing. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
        throw turnsNotSupported("pendingApprovalsFor")

    /**
     * Experimental: records [decisions] for the paused turn [runId] as [decide] does, for a person who is not the
     * turn's owner: all of them by one decider, each checked by the tool's approver rule. A run the store does not
     * have, an approval it does not have, and a decider the rule refuses for any of them throw
     * ExecutionConflictException with reason `RunNotFound`, the same for all three, and nothing is recorded. Returns
     * the approvals still pending that the rule accepts the decider for. The default implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
        throw turnsNotSupported("decideAsApprover")

    /**
     * Experimental: the approval [reference] names, the reference [PendingApproval.reference] carries, read from this
     * agent's execution store; null for a reference the store did not issue or no longer keeps. It checks no approver
     * rule: an application resolves the reference, checks that the caller may reach the run it names, then passes the
     * run id and approval id to [pendingApprovalsFor] or [decideAsApprover], which ask the rule. The default
     * implementation throws KAIT-E219.
     */
    @ExperimentalKaitApi
    public open suspend fun approvalByReference(reference: String): ApprovalRecord? =
        throw turnsNotSupported("approvalByReference")

    /**
     * Experimental, for agent runtimes: null when [arguments] decode as [tool]'s input, as its handler would decode
     * them, and why not otherwise; null for a tool that has no typed input. A runtime checks an approver's changed
     * arguments with it before it records them.
     */
    @ExperimentalKaitApi
    protected fun inputError(tool: Tool, arguments: JsonObject): String? =
        try {
            tool.decodes?.invoke(arguments)
            null
        } catch (e: ToolException) {
            e.message ?: "they do not decode"
        }

    /**
     * Experimental, for a runtime only: what [admission] admits under [approval] at [now], the execution store's time.
     * [ToolAdmission.Admitted] when the approval is approved, for this call's tool, arguments (the approver's, when
     * they changed them), principal, tenant and domain version, unexpired, and decided by someone the tool's approver
     * rule accepts; otherwise
     * [ToolAdmission.Denied]. It checks neither the run and step the approval names nor that it is used once: the
     * runtime loads [approval] from its execution store and records the call's start there, in one versioned write,
     * before it runs the admission.
     */
    @ExperimentalKaitApi
    protected suspend fun admitApproved(
        admission: ToolAdmission.NeedsApproval,
        approval: ApprovalRecord,
        now: Instant,
    ): ToolAdmission = admission.admitWith(approval, now)

    /** Experimental, for a runtime only: the turn that ended with [result]; see [Turn.Completed]. */
    @ExperimentalKaitApi
    protected fun completedTurn(result: AgentResult): Turn.Completed = Turn.Completed(result)

    /** Experimental, for a runtime only: run [runId] paused for [approvals]; see [Turn.AwaitingApproval]. */
    @ExperimentalKaitApi
    protected fun awaitingApproval(runId: String, approvals: List<PendingApproval>): Turn.AwaitingApproval =
        Turn.AwaitingApproval(runId, approvals)

    /** Experimental, for a runtime only: one event of a turn's run; see [TurnEvent.Progress]. */
    @ExperimentalKaitApi
    protected fun turnProgress(event: AgentEvent): TurnEvent.Progress = TurnEvent.Progress(event)

    /** Experimental, for a runtime only: an approval a paused turn waits for; see [PendingApproval]. */
    @ExperimentalKaitApi
    protected fun pendingApproval(
        approvalId: String,
        toolCallId: String,
        toolName: String,
        arguments: JsonObject,
        binding: ApprovalBinding,
        expiresAt: Instant,
    ): PendingApproval = PendingApproval(approvalId, toolCallId, toolName, arguments, binding, expiresAt)
}

/** Agent without typed context, for the common case. */
@OptIn(ExperimentalKaitApi::class)
public class SimpleAgent internal constructor(
    private val delegate: Agent<Unit>,
) : Agent<Unit>() {
    /** Experimental: the manifest of the agent this wraps; see [Agent.manifest]. */
    @ExperimentalKaitApi
    override fun manifest(): JsonObject = delegate.manifest()

    /** Runs one turn; see [Agent.invoke]. */
    override suspend fun invoke(
        message: String,
        conversationId: String?,
        context: Unit,
    ): AgentResult = delegate.invoke(message, conversationId, context)

    /** Experimental: runs one turn whose reply must pass [output]; see [Agent.invokeStructuredOutput]. */
    @ExperimentalKaitApi
    override suspend fun <T> invokeStructuredOutput(
        message: String,
        conversationId: String?,
        context: Unit,
        output: StructuredOutput<T>,
    ): StructuredResult<T> = delegate.invokeStructuredOutput(message, conversationId, context, output)

    /** Streams one run; see [Agent.stream]. */
    override fun stream(
        message: String,
        conversationId: String?,
        context: Unit,
    ): Flow<AgentEvent> = delegate.stream(message, conversationId, context)

    /** Experimental: streams one run under the caller's [runId]; see [Agent.stream]. */
    @ExperimentalKaitApi
    override fun stream(
        message: String,
        conversationId: String?,
        context: Unit,
        runId: String,
    ): Flow<AgentEvent> = delegate.stream(message, conversationId, context, runId)

    /** Experimental: plain Kotlin over managed operations; see [Agent.runScope]. */
    @ExperimentalKaitApi
    override suspend fun <T> runScope(
        context: Unit,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = delegate.runScope(context, events, block)

    /** Experimental: store-backed run scope; see [Agent.runScope]. */
    @ExperimentalKaitApi
    override suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: Unit,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = delegate.runScope(executionStore, runId, context, events, block)

    /** Experimental: runs one turn that can pause for a person; see [Agent.start]. */
    @ExperimentalKaitApi
    override suspend fun start(message: String, conversationId: String?, context: Unit, runId: String, owner: TurnOwner?): Turn =
        delegate.start(message, conversationId, context, runId, owner)

    /** Experimental: continues a paused turn; see [Agent.resume]. */
    @ExperimentalKaitApi
    override suspend fun resume(runId: String, context: Unit, owner: TurnOwner?, vararg decisions: ApprovalDecision): Turn =
        delegate.resume(runId, context, owner, *decisions)

    /** Experimental: the streaming form of [start]; see [Agent.streamTurn]. */
    @ExperimentalKaitApi
    override fun streamTurn(
        message: String,
        conversationId: String?,
        context: Unit,
        runId: String,
        owner: TurnOwner?,
    ): Flow<TurnEvent> = delegate.streamTurn(message, conversationId, context, runId, owner)

    /** Experimental: the streaming form of [resume]; see [Agent.streamResume]. */
    @ExperimentalKaitApi
    override fun streamResume(runId: String, context: Unit, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> =
        delegate.streamResume(runId, context, owner, *decisions)

    /** Experimental: the approvals a paused turn still waits for; see [Agent.pendingApprovals]. */
    @ExperimentalKaitApi
    override suspend fun pendingApprovals(runId: String, owner: TurnOwner?): List<PendingApproval> =
        delegate.pendingApprovals(runId, owner)

    /** Experimental: records decisions for a paused turn without continuing it; see [Agent.decide]. */
    @ExperimentalKaitApi
    override suspend fun decide(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): List<PendingApproval> =
        delegate.decide(runId, owner, *decisions)

    /** Experimental: an approver's view of a paused turn's approvals; see [Agent.pendingApprovalsFor]. */
    @ExperimentalKaitApi
    override suspend fun pendingApprovalsFor(runId: String, approvalId: String, approver: String): List<PendingApproval> =
        delegate.pendingApprovalsFor(runId, approvalId, approver)

    /** Experimental: records an approver's decisions for a paused turn; see [Agent.decideAsApprover]. */
    @ExperimentalKaitApi
    override suspend fun decideAsApprover(runId: String, vararg decisions: ApprovalDecision): List<PendingApproval> =
        delegate.decideAsApprover(runId, *decisions)

    /** Experimental: the approval a reference names; see [Agent.approvalByReference]. */
    @ExperimentalKaitApi
    override suspend fun approvalByReference(reference: String): ApprovalRecord? = delegate.approvalByReference(reference)

    /** Experimental: runs one turn that can pause for a person; see [Agent.start]. */
    @ExperimentalKaitApi
    public suspend fun start(message: String, conversationId: String? = null, runId: String, owner: TurnOwner? = null): Turn =
        start(message, conversationId, Unit, runId, owner)

    /** Experimental: continues a paused turn after recording [decisions]; see [Agent.resume]. */
    @ExperimentalKaitApi
    public suspend fun resume(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): Turn =
        resume(runId, Unit, owner, *decisions)

    /** Experimental: the streaming form of [start]; see [Agent.streamTurn]. */
    @ExperimentalKaitApi
    public fun streamTurn(message: String, conversationId: String? = null, runId: String, owner: TurnOwner? = null): Flow<TurnEvent> =
        streamTurn(message, conversationId, Unit, runId, owner)

    /** Experimental: the streaming form of [resume]; see [Agent.streamResume]. */
    @ExperimentalKaitApi
    public fun streamResume(runId: String, owner: TurnOwner?, vararg decisions: ApprovalDecision): Flow<TurnEvent> =
        streamResume(runId, Unit, owner, *decisions)

    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
    public suspend fun invoke(message: String, conversationId: String? = null): AgentResult =
        invoke(message, conversationId, Unit)

    @JvmName("invokeStructuredValueSimple")
    /**
     * Runs one turn and returns the final reply parsed as [T]. The model is asked for JSON matching the schema of [T];
     * a reply that fails to parse, breaks the schema, or gets a message back from [validator] is repaired up to
     * `structuredRepairAttempts` times, then throws [StructuredOutputException].
     */
    public suspend inline fun <reified T> invoke(
        message: String,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): T = invoke<T>(message, conversationId, Unit, validator)

    @JvmName("invokeStructuredResultSimple")
    /** Runs one turn and returns the parsed value with usage and run id. */
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> = invokeStructured<T>(message, conversationId, Unit, validator)

    /**
     * Streams one run as [AgentEvent]s: tokens and tool events from every model call, ending with
     * [AgentEvent.Completed], or a thrown [KaitException] subtype. The flow is cold; each collection starts a run.
     */
    public fun stream(message: String, conversationId: String? = null): Flow<AgentEvent> =
        stream(message, conversationId, Unit)

    /** Experimental: plain Kotlin over managed operations; see [Agent.runScope]. */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        events: (suspend (AgentEvent) -> Unit)? = null,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = runScope(Unit, events, block)

    /** Experimental: store-backed run scope; see [Agent.runScope]. */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        events: (suspend (AgentEvent) -> Unit)? = null,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = runScope(executionStore, runId, Unit, events, block)
}
