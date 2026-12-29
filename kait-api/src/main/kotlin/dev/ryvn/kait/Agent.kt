@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Clock
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The settings of an agent, written inside `createAgent { }`: set [model], which is required, and change any default
 * you need; the block then returns the agent. What it collects becomes an [AgentSpec], in kait-core and on an
 * [AgentRuntime]. The settings are checked when the block
 * returns: a missing model, a step, parallel or provider-attempt limit below 1, a negative retry, repair or reask
 * count, a timeout that is not positive, or two tools with one name throws [KaitConfigurationException] KAIT-E216
 * and no agent is built; a blank or repeated restriction name, or a second tool with a registered name, throws it
 * as soon as it is added.
 */
@KaitDsl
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

    /**
     * Conversation history store keyed by conversationId; null (default) keeps no history, and a call that passes a
     * conversationId then fails with KAIT-E210. A run saves once, when it has its answer: one that fails before saves
     * nothing, and a save that fails throws [CheckpointException] (KAIT-E106) with the answer in `exception.result`.
     * Runs of one conversation wait for each other within this agent instance only; between two instances the later
     * save fails with KAIT-E124, or overwrites the other turn when the checkpointer's `versioning` is `LastWriterWins`.
     */
    public var checkpointer: Checkpointer? = null

    /**
     * Maximum model rounds per run; default 8. A turn of [Agent.start] counts them over every resume. A run that still
     * asks for tools in its last round throws [MaxStepsExceededException] (KAIT-E101) and saves nothing to its
     * conversation. What the tools of earlier rounds wrote stands, so running the task again can write it again; only a
     * system that drops a repeated idempotency key prevents that.
     */
    public var maxSteps: Int = 8

    /** Maximum read or parallel-write tool calls executed concurrently; default 8. Writes run serially unless declared parallel. */
    public var maxParallelTools: Int = 8

    /**
     * Experimental: the most characters of one tool's output this agent sends its model; default 80,000, null for no limit.
     * Of a longer output the model gets the head, and a sentence that says how long it was and how to read on: with the
     * read tool `read_tool_output`, which the agent offers from then on and which reads the outputs of its own run only. An
     * agent with a tool of that name keeps its own and offers none. Your code gets the first 1,048,576 characters, in
     * [RunToolCall.fullText], and middleware around the tool sees it uncut. Characters are UTF-16 units, not tokens, and
     * the default is not measured: set it to what your model's context leaves for one output.
     */
    @ExperimentalKaitApi
    public var maxToolOutputChars: Int? = 80_000

    /**
     * Bound on one whole run; default 120 seconds, null disables it. [Agent.start] and each [Agent.resume] of a turn have
     * it anew. It counts the wait for a busy conversation, every model call, retry, tool and structured repair, and on
     * expiry throws [KaitTimeoutException] (KAIT-E103). It cancels a tool that is running but cannot undo it: a write cut
     * off this way may have taken effect. Cleanup hooks run after it, for up to [cleanupTimeout].
     */
    public var timeout: Duration? = 120.seconds

    /**
     * Bound on each provider request, and on a stream on the wait for each chunk; default null, so only [timeout] bounds
     * a call. A request that runs over is retried up to [maxRetries] times, then throws [KaitTimeoutException] with
     * `perModelCall` true.
     */
    public var modelCallTimeout: Duration? = null

    /**
     * Experimental: the longest each run of a tool's handler may take, retries each getting their own; default null,
     * so only the run timeout bounds it. Approval, waiting for a slot and the waits between retries do not count. One
     * that runs over fails with ToolTimeoutException (KAIT-E113) and what it returns later is dropped: a read retries
     * under its tool's `ToolRetryPolicy.Transient`, a write retries with the same idempotency key only under it, and
     * any other write ends as UnknownToolOutcomeException (KAIT-E123). A tool declared with its own `timeout` uses
     * that instead. Must be at least 1 millisecond and at most 24 hours (else KAIT-E216).
     */
    @ExperimentalKaitApi
    public var toolCallTimeout: Duration? = null

    /**
     * Retries of one model call on retryable provider failures, after its first attempt; default 3, so one call makes
     * at most 4 attempts, and 0 turns retries off. Retried, unless the provider's answer says otherwise
     * ([ProviderException.shouldRetry]): status 408, 409, 429 and 5xx, and network failures, but not an exhausted quota or
     * another 4xx. Never retried: a protocol or certificate failure, or a stream that already sent text. It never
     * repeats a tool: see [ToolRetryPolicy].
     */
    public var maxRetries: Int = 3

    /**
     * Cap on provider attempts across the whole run, retries, [KaitRun.callModel] calls and the requests of its child
     * agents included; default 64. Reaching it throws [LimitExceededException] even when [maxRetries] would allow
     * another attempt.
     */
    public var maxProviderAttempts: Int = 64

    /** Sampling temperature passed to the model; default null leaves the provider default. */
    public var temperature: Double? = null

    /**
     * When true, a tool call that fails or is denied throws and ends the run; default false, so the model reads the error
     * or the denial and the run goes on, and the caller of `invoke` is not told.
     */
    public var throwOnToolError: Boolean = false

    /**
     * Experimental: the text the model reads for a tool call that failed, from the tool's name and the failure; null,
     * the default, gives a [ToolException]'s own message, written for the model or naming the arguments' problem, and
     * for any other failure a fixed text with the tool's name and KAIT-E104, never the exception's message. Denials,
     * unknown outcomes and timeouts keep their own texts. Return text that is safe to send to the model provider.
     */
    @ExperimentalKaitApi
    public var toolErrorText: ((toolName: String, error: Throwable) -> String)? = null

    /**
     * Experimental: called once with the tool's name and the failure for each tool call that failed while the model
     * reads an error result in its place: the tool or a wrapToolCall middleware threw, timed out inside the tool, was
     * cancelled while its run was active, or a write's outcome is unknown. Denials are decisions, not failures, and
     * with [throwOnToolError] the failure reaches the caller instead. Null, the default, logs one WARN line on the
     * SLF4J logger `dev.ryvn.kait.core.ToolCalls` per failed call; a hook replaces that line. It runs on the tool
     * call's coroutine, so keep it short; an exception it throws fails the run, and never changes the call's outcome:
     * over a write whose outcome is unknown the run fails with KAIT-E123, the hook's exception suppressed in it.
     */
    @ExperimentalKaitApi
    public var onToolError: ((toolName: String, error: Throwable) -> Unit)? = null

    /**
     * Repair turns allowed for invalid structured output; default 1, then [StructuredOutputException] (KAIT-E105). A
     * repair asks the model again in the same run and offers it no tools, so no tool runs twice for it.
     */
    public var structuredRepairAttempts: Int = 1

    /** Experimental: maximum [ModelTurn.reask] rejections per run; default 2. */
    @ExperimentalKaitApi
    public var maxReasks: Int = 2

    /** Experimental: hold streamed text until afterModel accepts it; default false. */
    @ExperimentalKaitApi
    public var streamOnlyAcceptedText: Boolean = false

    /** Bound on afterAgent cleanup hooks; default 10 seconds, null disables it. */
    public var cleanupTimeout: Duration? = 10.seconds

    /**
     * Experimental: where [Agent.start] and [Agent.resume] keep a turn that pauses for a person, its approvals and the
     * record of each write it runs, and the totals of limits over every run; null by default. An agent with a tool declared
     * with `requireApproval` or `limitTotal`, or with a `budgetMiddleware` that has a `key`, needs one, and building it
     * without one throws KAIT-E216.
     */
    @ExperimentalKaitApi
    public var executionStore: ExecutionStore? = null

    /**
     * Experimental: where the agent keeps the bytes of files; null by default, and then it follows [executionStore]:
     * that store's own file store when it is a [FileStoreProvider], as the in-memory and the JDBC store are, and memory
     * when there is no execution store. With any other execution store the first file is refused with KAIT-E247.
     */
    @ExperimentalKaitApi
    public var fileStore: FileStore? = null

    /**
     * Experimental: the most bytes of one file, sent with a message or handed over by a tool with `toolFile`; default 16
     * MiB. A larger one keeps the run from starting (KAIT-E150), or is the tool's error.
     */
    @ExperimentalKaitApi
    public var maxFileBytes: Long = 16L * 1024 * 1024

    /** Experimental: the most files of one run, those of its message and those its tools hand over, each content counted once; default 32. */
    @ExperimentalKaitApi
    public var maxFilesPerRun: Int = 32

    /** Experimental: the most bytes all files of one run have together; default 64 MiB. */
    @ExperimentalKaitApi
    public var maxFileBytesPerRun: Long = 64L * 1024 * 1024

    /** Experimental: the media types a message may come with and a tool may hand over, such as `setOf("image/png")`; null, the default, for any. */
    @ExperimentalKaitApi
    public var fileMediaTypes: Set<String>? = null

    /** Experimental and no longer read: approval expiry is checked at the execution store's time, [ExecutionStore.now]. */
    @ExperimentalKaitApi
    @Deprecated("Not read: approval expiry is checked at the execution store's time. Give the store the clock instead.")
    public var clock: Clock = Clock.systemUTC()

    internal val toolsBuilder = ToolsBuilder<C>()
    internal val middlewareBuilder = MiddlewareBuilder<C>()
    internal val restrictions: MutableList<ToolRestriction<C>> = mutableListOf()

    /**
     * Adds an agent-wide veto check, run after the tool's own allow check and before wrapToolCall middleware, and again
     * before each retry of the call. It can only deny: a [ToolDecision.Deny], or an exception it throws, stops the call
     * and the handler never runs. It covers the tool calls this agent runs: its loop (`invoke`, `stream`), its run
     * scope's tool port and `callAfterApproval`. Calls that do not go through the agent skip it: a port from
     * `asUnmanagedPort`, [ManagedTool] and so the adapters built on it (kait-mcp's `Server.kaitTools`), and
     * [Tool.admit]. A blank or repeated [name] throws [KaitConfigurationException] KAIT-E216.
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
        maxToolOutputChars?.let { limit ->
            if (limit !in 1..MAX_KEPT_OUTPUT_CHARS) {
                invalidSetting("maxToolOutputChars must be from 1 to $MAX_KEPT_OUTPUT_CHARS, or null for no limit, but was $limit.")
            }
        }
        if (structuredRepairAttempts < 0) {
            invalidSetting("structuredRepairAttempts must not be negative, but was $structuredRepairAttempts.")
        }
        if (maxReasks < 0) invalidSetting("maxReasks must not be negative, but was $maxReasks.")
        if (maxFileBytes <= 0) invalidSetting("maxFileBytes must be positive, but was $maxFileBytes.")
        if (maxFilesPerRun <= 0) invalidSetting("maxFilesPerRun must be positive, but was $maxFilesPerRun.")
        if (maxFileBytesPerRun <= 0) invalidSetting("maxFileBytesPerRun must be positive, but was $maxFileBytesPerRun.")
        if (fileMediaTypes?.any { it.isBlank() } == true) invalidSetting("fileMediaTypes must not hold a blank type; pass types such as image/png, or null for any.")
        if (maxRetries < 0) invalidSetting("maxRetries must not be negative, but was $maxRetries; pass 0 to turn retries off.")
        if (maxProviderAttempts <= 0) {
            invalidSetting("maxProviderAttempts must be positive, but was $maxProviderAttempts.")
        }
        requirePositiveOrNull("timeout", timeout)
        requirePositiveOrNull("modelCallTimeout", modelCallTimeout)
        toolCallTimeout?.let { limit ->
            if (outOfToolTimeoutRange(limit)) {
                invalidSetting(
                    "toolCallTimeout must be from 1 millisecond to 24 hours, or null to leave tool handlers to the run " +
                        "timeout, but was $limit.",
                )
            }
        }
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
        val limited = tools.filter { it.limits.isNotEmpty() }.map { it.name }
        if (limited.isNotEmpty() && executionStore == null) {
            invalidSetting(
                "tool ${limited.joinToString { "'$it'" }} has a limit over every run but no executionStore is set, so its " +
                    "total could not be kept. Set executionStore = InMemoryExecutionStore() for one process, or a " +
                    "JdbcExecutionStore to count over several.",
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
            maxToolOutputChars = maxToolOutputChars,
            timeout = timeout,
            modelCallTimeout = modelCallTimeout,
            toolCallTimeout = toolCallTimeout,
            maxRetries = maxRetries,
            maxProviderAttempts = maxProviderAttempts,
            temperature = temperature,
            throwOnToolError = throwOnToolError,
            toolErrorText = toolErrorText ?: ::defaultToolErrorText,
            onToolError = onToolError,
            structuredRepairAttempts = structuredRepairAttempts,
            maxReasks = maxReasks,
            streamOnlyAcceptedText = streamOnlyAcceptedText,
            cleanupTimeout = cleanupTimeout,
            clock = @Suppress("DEPRECATION") clock,
            executionStore = executionStore,
            fileStore = fileStore,
            maxFileBytes = maxFileBytes,
            maxFilesPerRun = maxFilesPerRun,
            maxFileBytesPerRun = maxFileBytesPerRun,
            fileMediaTypes = fileMediaTypes?.toSet(),
        )
    }

    private fun requirePositiveOrNull(name: String, value: Duration?) {
        if (value != null && !value.isPositive()) invalidSetting("$name must be positive or null, but was $value.")
    }

    private fun invalidSetting(problem: String): Nothing =
        throw KaitConfigurationException("KAIT-E216", "Agent builder setting rejected: $problem The agent was not built.")
}

/** The most characters of one tool's output that are kept, the bound that the arguments of a tool call have. */
private const val MAX_KEPT_OUTPUT_CHARS = 1_048_576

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
    /** Experimental: the most characters of one tool's output the model is sent, or null; see [AgentBuilder.maxToolOutputChars]. */
    @ExperimentalKaitApi
    public val maxToolOutputChars: Int?,
    /** Whole-run timeout, or null. */
    public val timeout: Duration?,
    /** Per-provider-attempt timeout, or null. */
    public val modelCallTimeout: Duration?,
    /** Experimental: the bound on each run of a tool's handler, or null; see [AgentBuilder.toolCallTimeout]. */
    @ExperimentalKaitApi
    public val toolCallTimeout: Duration?,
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
    /** Experimental: the hook for a tool call that failed, or null for the runtime's default report; see [AgentBuilder.onToolError]. */
    @ExperimentalKaitApi
    public val onToolError: ((toolName: String, error: Throwable) -> Unit)?,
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
    /** Experimental: where the bytes of files are kept, or null to follow [executionStore]. */
    @ExperimentalKaitApi
    public val fileStore: FileStore?,
    /** Experimental: the most bytes of one file; see [AgentBuilder.maxFileBytes]. */
    @ExperimentalKaitApi
    public val maxFileBytes: Long,
    /** Experimental: the most files of one run; see [AgentBuilder.maxFilesPerRun]. */
    @ExperimentalKaitApi
    public val maxFilesPerRun: Int,
    /** Experimental: the most bytes all files of one run have together; see [AgentBuilder.maxFileBytesPerRun]. */
    @ExperimentalKaitApi
    public val maxFileBytesPerRun: Long,
    /** Experimental: the media types files may have, or null for any; see [AgentBuilder.fileMediaTypes]. */
    @ExperimentalKaitApi
    public val fileMediaTypes: Set<String>?,
) {
    /**
     * Experimental: versioned manifest; pass the [middleware] the runtime actually runs. It says what this spec declares.
     * A runtime adds what only it knows: which middleware is its own, the limits those set, the stores and its version.
     */
    @ExperimentalKaitApi
    public fun manifest(middleware: List<AgentMiddleware<C>> = this.middleware): JsonObject = agentManifest(
        model = model,
        tools = tools,
        middleware = middleware,
        maxSteps = maxSteps,
        maxParallelTools = maxParallelTools,
        timeout = timeout,
        maxProviderAttempts = maxProviderAttempts,
        structuredRepairAttempts = structuredRepairAttempts,
        maxReasks = maxReasks,
        cleanupTimeout = cleanupTimeout,
        throwOnToolError = throwOnToolError,
        restrictions = restrictions.map { it.name },
        retries = maxRetries,
        modelCallTimeout = modelCallTimeout,
        toolCallTimeout = toolCallTimeout,
        maxToolOutputChars = maxToolOutputChars,
    )
}

/** Experimental: builds agents from an [AgentSpec]; `runtime.createAgent { }` builds one on it. */
@ExperimentalKaitApi
public interface AgentRuntime {
    /** Short name of this runtime. */
    public val name: String

    /** Builds an agent; throws [KaitConfigurationException] for a spec feature this runtime cannot honour. */
    public fun <C> agent(spec: AgentSpec<C>): Agent<C>
}

/** Experimental: builds an agent on this runtime from the builder block, with no typed context; a model is required. */
@ExperimentalKaitApi
public fun AgentRuntime.createAgent(block: AgentBuilder<Unit>.() -> Unit): SimpleAgent =
    SimpleAgent(agent(AgentBuilder<Unit>().apply(block).spec()))

/** Experimental: builds an agent on this runtime from the builder block, with typed per-run context [C]; a model is required. */
@ExperimentalKaitApi
@JvmName("createAgentWithContext")
public fun <C> AgentRuntime.createAgent(block: AgentBuilder<C>.() -> Unit): Agent<C> =
    agent(AgentBuilder<C>().apply(block).spec())

/**
 * A shareable agent with typed per-run context [C]; safe for concurrent invokes.
 *
 * Its members are the stable calls. The experimental ones, such as [start], [resume], [runScope] and [manifest], are
 * extension functions in this package that call the agent's [AgentCalls].
 */
@SubclassOptInRequired(ExperimentalKaitApi::class)
public abstract class Agent<C> {
    /**
     * Experimental, for agent runtimes: what the experimental extension functions of this agent call, such as [start]
     * and [runScope]. A runtime implements [AgentCalls], often on the agent class itself, and returns it here.
     */
    @ExperimentalKaitApi
    protected abstract val calls: AgentCalls<C>

    internal val experimentalCalls: AgentCalls<C> get() = calls

    /**
     * Runs one turn with per-run [context] in [conversationId] (null, the default, keeps no history) and returns the
     * final result, as `invoke(message, ctx)`; failures throw [KaitException] subtypes. Neither the result nor the
     * exception says whether a write tool ran, and a second call is a new run that can write again: ask a
     * [WriteCallRecorder] before you repeat a failed one. It never pauses for a person: a step that calls a tool declared
     * with `requireApproval` fails with KAIT-E135 before any tool of the step runs; use [start] for that. [context]
     * reaches tools and hooks and is never stored in history.
     */
    public abstract suspend fun invoke(
        message: String,
        context: C,
        conversationId: String? = null,
    ): AgentResult

    /**
     * Runs one turn in [conversationId] (null, the default, keeps no history) and returns the final reply parsed as
     * [T]. The model is asked for JSON matching the schema of [T]; a reply that fails to parse, breaks the schema, or
     * gets a message back from [validator] is repaired up to `structuredRepairAttempts` times, then throws
     * [StructuredOutputException].
     */
    @OptIn(ExperimentalSerializationApi::class)
    @JvmName("invokeStructuredValue")
    public suspend inline fun <reified T> invoke(
        message: String,
        context: C,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): T = invokeStructuredValue(message, conversationId, context, serializer<T>(), validator).value

    /** Runs one turn in [conversationId] (null, the default, keeps no history) and returns the parsed value with usage and run id. */
    @OptIn(ExperimentalSerializationApi::class)
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        context: C,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> =
        invokeStructuredValue(message, conversationId, context, serializer<T>(), validator)

    /**
     * Not for direct use: the stable inline [invoke] and [invokeStructured] call it, so their callers' bytecode refers
     * only to this stable member and not to the experimental [StructuredOutput] or [AgentCalls].
     */
    @PublishedApi
    internal suspend fun <T> invokeStructuredValue(
        message: String,
        conversationId: String?,
        context: C,
        serializer: KSerializer<T>,
        validator: (T) -> String?,
    ): StructuredResult<T> =
        calls.invokeStructuredOutput(message, context, StructuredOutput(serializer, validator), conversationId)

    /**
     * Streams one run with per-run [context] in [conversationId] (null, the default, keeps no history) as [AgentEvent]s:
     * tokens and tool events from every model call, ending with [AgentEvent.Completed], or a thrown [KaitException]
     * subtype. The flow is cold; each collection starts a run. Cancelling the collection cancels the run and delivers no
     * further event, so a tool call still running has an [AgentEvent.ToolStarted] without its [AgentEvent.ToolFinished]:
     * treat such a write as `Unknown`.
     * A write tool's handler starts only after the coroutine collecting this flow took its [AgentEvent.ToolStarted]
     * (its emit returned), so a write the collector got no `ToolStarted` for never started; read tools are not waited
     * for, and an operator that buffers before your code (`buffer`, `flowOn`) is the collector this wait sees.
     */
    public abstract fun stream(
        message: String,
        context: C,
        conversationId: String? = null,
    ): Flow<AgentEvent>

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

    /**
     * Experimental, for a runtime only: whether the call of [admission] needs a person, as the tool's
     * `requireApproval(onlyWhen = ...)` says of it; true without one. [earlier] are the arguments of the turn's calls of
     * the tool that count before it, oldest first; only a rule with an [approvalReason] reads them, and a runtime that
     * cannot tell them asks a person instead. It throws what the condition throws, and then the call needs a person. The
     * runtime keeps the answer in its execution store.
     */
    @ExperimentalKaitApi
    protected suspend fun needsPerson(admission: ToolAdmission.NeedsApproval, earlier: List<JsonObject>): Boolean =
        admission.needsPerson(earlier)

    /**
     * Experimental, for a runtime only: the `because` of the `requireApproval` of [tool], for [PendingApproval.because]:
     * a function of a call's arguments and of those of the turn's earlier calls that count, which throws what `because`
     * throws. Null when the tool declares none, and then its rule reads each call alone.
     */
    @ExperimentalKaitApi
    protected fun approvalReason(tool: Tool): ((arguments: JsonObject, earlier: List<JsonObject>) -> String)? = tool.approvalReason

    /**
     * Experimental, for a runtime only: [admission] admitted without an approval, for a call whose kept [needsPerson]
     * answer is false; [ToolAdmission.Denied] when the tool's approval has no `onlyWhen`, so that every call needs one.
     */
    @ExperimentalKaitApi
    protected fun admitUnasked(admission: ToolAdmission.NeedsApproval): ToolAdmission = admission.admitUnasked()

    /**
     * Experimental, for a runtime only: what the call of [admission] counts toward its tool's limits (`limitTotal`); empty for
     * a call that counts nothing. A runtime that asks it of an admitted call takes over to hold every claim in the start of
     * the call's step, the field `limits` of its intent. The handler of a limited tool whose claims were not asked for never
     * runs (KAIT-E248).
     */
    @ExperimentalKaitApi
    protected fun limitClaims(admission: ToolAdmission): List<LimitClaim> = when (admission) {
        is ToolAdmission.Denied -> emptyList()
        is ToolAdmission.NeedsApproval -> admission.claims
        is ToolAdmission.Admitted -> admission.claimLimits()
    }

    /** Experimental, for a runtime only: the turn that ended with [result]; see [Turn.Completed]. */
    @ExperimentalKaitApi
    protected fun completedTurn(result: AgentResult): Turn.Completed = Turn.Completed(result)

    /** Experimental, for a runtime only: run [runId] paused for [approvals]; see [Turn.AwaitingApproval]. */
    @ExperimentalKaitApi
    protected fun awaitingApproval(runId: String, approvals: List<PendingApproval>): Turn.AwaitingApproval =
        Turn.AwaitingApproval(runId, approvals)

    /** Experimental, for a runtime only: run [runId] stopped for [request], which it has seen; see [Turn.Stopped]. */
    @ExperimentalKaitApi
    protected fun stoppedTurn(runId: String, request: StopRequest): Turn.Stopped = Turn.Stopped(runId, request)

    /**
     * Experimental, for a runtime only: [error], which ends a run, once it says which calls the run made; see
     * [KaitException.toolCalls]. What an inner run put on the same exception is replaced, and an error of another type is
     * returned unchanged.
     */
    @ExperimentalKaitApi
    protected fun <E : Throwable> failedRun(error: E, toolCalls: List<RunToolCall>, allToolCallsRecorded: Boolean): E {
        if (error is KaitException) error.calls = FailedRunCalls(toolCalls.toList(), allToolCallsRecorded)
        return error
    }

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
    /** Experimental: the calls of the agent this wraps. */
    @ExperimentalKaitApi
    override val calls: AgentCalls<Unit> get() = delegate.experimentalCalls

    /** Runs one turn; see [Agent.invoke]. */
    override suspend fun invoke(
        message: String,
        context: Unit,
        conversationId: String?,
    ): AgentResult = delegate.invoke(message, context, conversationId)

    /** Streams one run; see [Agent.stream]. */
    override fun stream(
        message: String,
        context: Unit,
        conversationId: String?,
    ): Flow<AgentEvent> = delegate.stream(message, context, conversationId)

    /**
     * Sends [message] to the agent and returns its final answer, with the usage and the run id. The run calls the
     * model and your tools until the model answers, within the limits set in `createAgent { }`; by default 8 model
     * rounds (`maxSteps`), 120 seconds for the whole run (`timeout`) and 3 retries of a failed model call
     * (`maxRetries`). [conversationId] null, the default, keeps no history; a conversation id needs a `checkpointer`
     * (KAIT-E210). Failures throw [KaitException] subtypes, each with its `KAIT-E` code. Neither the result nor the
     * exception says whether a write tool ran: ask a [WriteCallRecorder] before you repeat a failed call.
     */
    public suspend fun invoke(message: String, conversationId: String? = null): AgentResult =
        invoke(message, Unit, conversationId)

    /**
     * Runs one turn and returns the final reply parsed as [T]. The model is asked for JSON matching the schema of [T];
     * a reply that fails to parse, breaks the schema, or gets a message back from [validator] is repaired up to
     * `structuredRepairAttempts` times, then throws [StructuredOutputException].
     */
    @JvmName("invokeStructuredValueSimple")
    public suspend inline fun <reified T> invoke(
        message: String,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): T = invoke<T>(message, Unit, conversationId, validator)

    /** Runs one turn and returns the parsed value with usage and run id. */
    @JvmName("invokeStructuredResultSimple")
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        conversationId: String? = null,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> = invokeStructured<T>(message, Unit, conversationId, validator)

    /**
     * Sends [message] to the agent and streams the run as [AgentEvent]s: text tokens and tool events from every model
     * call, ending with [AgentEvent.Completed], or a thrown [KaitException] subtype. The flow is cold: each collection
     * starts a new run, whose tools may run again. A failed tool is an [AgentEvent.ToolFinished] with `isError` true, not
     * an exception, unless `throwOnToolError` is set. The limits and defaults of [invoke] apply; [conversationId] null, the
     * default, keeps no history.
     */
    public fun stream(message: String, conversationId: String? = null): Flow<AgentEvent> =
        stream(message, Unit, conversationId)
}
