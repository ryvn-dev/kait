@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.KSerializer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.serializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Experimental managed model operations inside [KaitRunScope]. */
@ExperimentalKaitApi
public class ManagedModel internal constructor(
    private val completeCall: suspend (List<Message>) -> ModelResponse,
) {
    /** One managed model call: middleware, retries, timeout, budget, and usage apply. */
    public suspend fun complete(messages: List<Message>): ModelResponse =
        completeCall(messages)

    /** One managed model call with a single user [prompt]. */
    public suspend fun complete(prompt: String): ModelResponse =
        completeCall(listOf(Message.User(prompt)))
}

/** Experimental managed tool operations inside [KaitRunScope]. */
@ExperimentalKaitApi
public class ManagedTools internal constructor(
    private val callTool: suspend (String, kotlinx.serialization.json.JsonObject) -> ToolResult,
) {
    /** Calls a registered tool through the same gate as the agent loop. */
    public suspend fun call(
        name: String,
        arguments: kotlinx.serialization.json.JsonObject,
    ): ToolResult = callTool(name, arguments)
}

/**
 * Experimental run scope: plain Kotlin strategies use managed model/tool
 * operations without entering the ReAct loop. Agent-level before/after hooks
 * do not run; wrapModelCall/wrapToolCall, gate, budget, timeout, retries,
 * provider-attempt limits, and usage accounting do.
 */
@ExperimentalKaitApi
public class KaitRunScope<C> internal constructor(
    /** Identity of this run scope. */
    public val runId: String,
    /** Managed model operations. */
    public val model: ManagedModel,
    /** Managed tool operations. */
    public val tools: ManagedTools,
    private val usageOf: () -> Usage,
    private val modelCalls: RunModelCalls,
    private val durable: DurableRunState? = null,
) {
    /** Usage recorded by managed model calls in this scope so far. */
    public fun usage(): Usage = usageOf()

    /** Child scope: new run id, same managed operations and usage meter. */
    @ExperimentalKaitApi
    public suspend fun <T> child(block: suspend KaitRunScope<C>.() -> T): T {
        val child = KaitRunScope<C>(
            java.util.UUID.randomUUID().toString(), model, tools, usageOf, modelCalls, durable,
        )
        val parentAttempts = currentCoroutineContext()[KaitRun]?.providerAttempts
        return withContext(
            KaitRun(child.runId, modelCalls, parentAttempts ?: java.util.concurrent.atomic.AtomicInteger(0)),
        ) { child.block() }
    }

    /**
     * Experimental durable step: records intent in the execution store before
     * running [block], then its confirmed result or failure. A completed step
     * returns the stored result without running [block] again; a failed step
     * rethrows [DurableStepFailedException]; a step left started has an unknown
     * outcome and throws [ExecutionConflictException] instead of running again.
     * Cancellation mid-block leaves the step started. Requires a scope opened
     * with an execution store and a stable run id.
     */
    @ExperimentalKaitApi
    public suspend fun <T> durableStep(
        id: String,
        version: Int,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "durableStep '$id' needs an execution store, but this run scope has none, so nothing " +
                "would be recorded. Open the scope with runScope(context, executionStore, runId) " +
                "using a stable run id.",
        )
        val key = StepKey(id, version)
        state.mutex.withLock {
            val stored = state.store.loadRun(state.runId)
            if (stored == null) {
                state.version = state.store.saveRun(
                    state.runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION,
                )
            } else {
                if (state.version == RunSnapshot.NO_VERSION) state.version = stored.run.version
                when (val record = stored.step(key)) {
                    is StepRecord.Completed -> return Json.decodeFromJsonElement(
                        serializer, record.result.jsonObject.getValue("result"),
                    )
                    is StepRecord.Failed -> throw DurableStepFailedException(
                        state.runId, key,
                        record.error.jsonObject["message"]?.jsonPrimitive?.content ?: "recorded failure",
                    )
                    is StepRecord.Started -> throw ExecutionConflictException(
                        state.runId, ExecutionConflictReason.StepOutcomeUnknown,
                        expectedVersion = state.version, actualVersion = stored.run.version, step = key,
                    )
                    null -> Unit
                }
            }
            state.version = state.store.startStep(
                state.runId, key,
                buildJsonObject { put("step", id); put("version", version) },
                state.version,
            )
        }
        val result = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            state.mutex.withLock {
                state.version = state.store.failStep(
                    state.runId, key,
                    buildJsonObject {
                        put("v", 1)
                        put("type", e::class.qualifiedName ?: "Throwable")
                        put("message", e.message ?: e.toString())
                    },
                    state.version,
                )
            }
            throw e
        }
        state.mutex.withLock {
            state.version = state.store.completeStep(
                state.runId, key,
                buildJsonObject {
                    put("v", 1)
                    put("result", Json.encodeToJsonElement(serializer, result))
                },
                state.version,
            )
        }
        return result
    }

    /** Experimental durable step with the serializer for [T] inferred; see the serializer overload. */
    @ExperimentalKaitApi
    public suspend inline fun <reified T> durableStep(
        id: String,
        version: Int,
        noinline block: suspend KaitRunScope<C>.() -> T,
    ): T = durableStep(id, version, serializer<T>(), block)

    /** Bounds [block] by [timeout]; expiry throws [KaitTimeoutException]. */
    @ExperimentalKaitApi
    public suspend fun <T> withDeadline(
        timeout: kotlin.time.Duration,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = try {
        withTimeout(timeout) { block() }
    } catch (e: TimeoutCancellationException) {
        if (!currentCoroutineContext().isActive) throw e
        throw KaitTimeoutException(timeout)
    }
}

@OptIn(ExperimentalKaitApi::class)
internal class DurableRunState(
    val store: ExecutionStore,
    val runId: String,
) {
    val mutex: Mutex = Mutex()
    var version: Long = RunSnapshot.NO_VERSION
}

@KaitDsl
/** Builder for [createAgent]; set [model] and options, then the block returns an agent. */
public class AgentBuilder<C> internal constructor() {
    /** The chat model used for every model call; required, building without it fails. */
    public var model: ChatModel? = null

    /** Static or computed system prompt; null (default) sends none. */
    public var systemPrompt: String? = null

    internal var dynamicSystemPrompt:
        (suspend (C, AgentState) -> String?)? = null

    /** Static or computed system prompt; null (default) sends none. */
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

    /** Retries on retryable provider failures; default 3. */
    public var retries: Int = 3

    /** Cap on total provider attempts per run; default 64. */
    public var maxProviderAttempts: Int = 64

    /** Sampling temperature passed to the model; default null leaves the provider default. */
    public var temperature: Double? = null

    /** When true a tool failure throws instead of returning error feedback; default false. */
    public var throwOnToolError: Boolean = false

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

    internal val toolsBuilder = ToolsBuilder<C>()
    internal val middlewareBuilder = MiddlewareBuilder<C>()
    internal val restrictions: MutableList<ToolRestriction<C>> = mutableListOf()

    /** Adds an agent-wide veto check applied to every tool call before execution. */
    public fun restrictTools(
        name: String,
        restrict: suspend (ToolCallRequest, C) -> ToolDecision,
    ) {
        require(name.isNotBlank()) { "Restriction name must not be blank." }
        require(restrictions.none { it.name == name }) {
            "Duplicate restriction name: '$name'."
        }
        restrictions += ToolRestriction(name, restrict)
    }

    /** Tools offered to the model; empty by default. */
    public fun tools(block: ToolsBuilder<C>.() -> Unit) {
        toolsBuilder.block()
    }

    /** Registers middleware hooks around the run, model calls, and tool calls. */
    public fun middleware(block: MiddlewareBuilder<C>.() -> Unit) {
        middlewareBuilder.block()
    }

    internal fun build(): Agent<C> = Agent(validatedConfig())

    internal fun validatedConfig(): AgentConfig<C> {
        val model = requireNotNull(model) { "createAgent requires a model: model = ..." }
        require(maxSteps > 0) { "maxSteps must be positive." }
        require(maxParallelTools > 0) { "maxParallelTools must be positive." }
        require(structuredRepairAttempts >= 0) {
            "structuredRepairAttempts must not be negative."
        }
        require(maxReasks >= 0) { "maxReasks must not be negative." }
        val userMiddleware = middlewareBuilder.middleware.toList()
        val middleware = if (retries > 0 && userMiddleware.none { it is RetryMiddleware<*> }) {
            userMiddleware + RetryMiddleware<C>(retries)
        } else {
            userMiddleware
        }
        val tools = toolsBuilder.tools + middleware.flatMap { it.tools }
        val duplicates = tools.groupBy { it.name }.filterValues { it.size > 1 }.keys
        require(duplicates.isEmpty()) { "Duplicate tool names: ${duplicates.joinToString()}." }
        return config(model, tools, middleware)
    }

    internal fun config(
        model: ChatModel,
        tools: List<Tool>,
        middleware: List<AgentMiddleware<C>>,
    ): AgentConfig<C> {
        require(modelCallTimeout == null || modelCallTimeout!!.isPositive()) {
            "modelCallTimeout must be positive or null."
        }
        return AgentConfig(
            restrictions = restrictions.toList(),
            model = model,
            systemPrompt = systemPrompt,
            dynamicSystemPrompt = dynamicSystemPrompt,
            tools = tools,
            middleware = middleware,
            checkpointer = checkpointer,
            maxSteps = maxSteps,
            maxParallelTools = maxParallelTools,
            timeout = timeout,
            temperature = temperature,
            throwOnToolError = throwOnToolError,
            structuredRepairAttempts = structuredRepairAttempts,
            maxReasks = maxReasks,
            streamOnlyAcceptedText = streamOnlyAcceptedText,
            cleanupTimeout = cleanupTimeout,
            maxProviderAttempts = maxProviderAttempts,
            modelCallTimeout = modelCallTimeout,
            retries = retries,
        )
    }
}

internal class AgentConfig<C>(
    val restrictions: List<ToolRestriction<C>> = emptyList(),
    val model: ChatModel,
    val systemPrompt: String?,
    val dynamicSystemPrompt: (suspend (C, AgentState) -> String?)? = null,
    val tools: List<Tool>,
    val middleware: List<AgentMiddleware<C>>,
    val checkpointer: Checkpointer?,
    val maxSteps: Int,
    val maxParallelTools: Int,
    val timeout: Duration?,
    val temperature: Double?,
    val throwOnToolError: Boolean,
    val structuredRepairAttempts: Int,
    val maxReasks: Int = 2,
    val streamOnlyAcceptedText: Boolean = false,
    val cleanupTimeout: Duration?,
    val maxProviderAttempts: Int,
    val modelCallTimeout: Duration? = null,
    val retries: Int = 3,
)

/** Creates an [Agent] from a model, tools, and middleware. */
public fun createAgent(block: AgentBuilder<Unit>.() -> Unit): SimpleAgent =
    AgentBuilder<Unit>().apply(block).buildSimple()

@JvmName("createAgentWithContext")
/** Builds an agent from this builder block; a model is required. */
public fun <C> createAgent(block: AgentBuilder<C>.() -> Unit): Agent<C> =
    AgentBuilder<C>().apply(block).build()

internal fun AgentBuilder<Unit>.buildSimple(): SimpleAgent =
    SimpleAgent(validatedConfig())

/** A shareable agent with typed per-run context [C]; safe for concurrent invokes. */
public open class Agent<C> internal constructor(
    private val config: AgentConfig<C>,
) {
    private val model: ChatModel = config.model
    private val systemPrompt: String? = config.systemPrompt
    private val dynamicSystemPrompt = config.dynamicSystemPrompt
    private val tools: List<Tool> = config.tools
    private val middleware: List<AgentMiddleware<C>> = config.middleware
    private val restrictions: List<ToolRestriction<C>> = config.restrictions
    private val checkpointer: Checkpointer? = config.checkpointer
    private val maxSteps: Int = config.maxSteps
    private val maxParallelTools: Int = config.maxParallelTools
    private val timeout: Duration? = config.timeout
    private val temperature: Double? = config.temperature
    private val throwOnToolError: Boolean = config.throwOnToolError
    private val structuredRepairAttempts: Int = config.structuredRepairAttempts
    private val maxReasks: Int = config.maxReasks
    private val streamOnlyAcceptedText: Boolean = config.streamOnlyAcceptedText
    private val cleanupTimeout: Duration? = config.cleanupTimeout
    private val maxProviderAttempts: Int = config.maxProviderAttempts
    private val modelCallTimeout: Duration? = config.modelCallTimeout
    private val toolSpecs: List<ToolSpec> = tools.map { it.spec }
    private val toolsByName: Map<String, Tool> = tools.associateBy { it.name }
    private val retryMiddleware: List<AgentMiddleware<C>> = middleware.filter { it is RetryMiddleware<*> }
    private val threadLocks = ThreadLocks()

    @ExperimentalKaitApi
    /** Experimental: returns the versioned agent manifest as JSON. */
    public fun manifest(): kotlinx.serialization.json.JsonObject = agentManifest(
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
        retries = config.retries,
        modelCallTimeout = modelCallTimeout,
    )

    @ExperimentalKaitApi
    /** Experimental: returns the versioned agent manifest as a JSON string. */
    public fun manifestJson(): String =
        manifestPrinter.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            manifest(),
        )
    /**
     * Invokes with per-run [context] and no conversation history. On an
     * `Agent<String>` the second argument is the context, not a
     * conversation id; use the three-argument
     * `invoke(message, conversationId, context)` for history.
     */
    public suspend fun invoke(message: String, context: C): AgentResult =
        invoke(message, null, context)

    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
    public suspend fun invoke(
        message: String,
        conversationId: String?,
        context: C,
    ): AgentResult =
        run(message, conversationId, context, structured = null, emit = null)

    @OptIn(ExperimentalSerializationApi::class)
    @JvmName("invokeStructuredValue")
    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
    public suspend inline fun <reified T> invoke(
        message: String,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): T = decodeStructured(message, null, context, serializer<T>(), validator).value

    @OptIn(ExperimentalSerializationApi::class)
    @JvmName("invokeStructuredValueInThread")
    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
    public suspend inline fun <reified T> invoke(
        message: String,
        conversationId: String?,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): T = decodeStructured(message, conversationId, context, serializer<T>(), validator).value

    @OptIn(ExperimentalSerializationApi::class)
    /** Runs one turn and returns the parsed value with usage and run id. */
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> =
        decodeStructured(message, null, context, serializer<T>(), validator)

    @OptIn(ExperimentalSerializationApi::class)
    @JvmName("invokeStructuredResultInThread")
    /** Runs one turn and returns the parsed value with usage and run id. */
    public suspend inline fun <reified T> invokeStructured(
        message: String,
        conversationId: String?,
        context: C,
        noinline validator: (T) -> String? = { null },
    ): StructuredResult<T> =
        decodeStructured(message, conversationId, context, serializer<T>(), validator)

    @OptIn(ExperimentalSerializationApi::class)
    @PublishedApi
    internal suspend fun <T> decodeStructured(
        message: String,
        conversationId: String?,
        context: C,
        serializer: kotlinx.serialization.KSerializer<T>,
        validator: (T) -> String? = { null },
    ): StructuredResult<T> {
        val schema = schemaCache.getOrPut(JsonSchema.signature(serializer.descriptor)) {
            JsonSchema.objectRoot(serializer.descriptor, "Structured output")
        }
        var decoded: T? = null
        var decodeError: Exception? = null
        var lastField: String? = null
        var lastRawReply: String? = null
        val structured = StructuredSpec(
            schema = schema,
            schemaName = serializer.descriptor.serialName.substringAfterLast('.'),
            typeName = serializer.descriptor.serialName,
            validate = { text ->
                val json = extractJsonObject(text)
                if (json != null && hasSecondJsonObject(text)) {
                    lastRawReply = text
                    StructuredValidation(
                        "several JSON objects in the reply; reply with one JSON object",
                        StructuredOutputFailure.Parse,
                        rawReply = text,
                    )
                } else if (json == null) {
                    lastRawReply = text
                    StructuredValidation(
                        "no JSON object found in the reply",
                        StructuredOutputFailure.Parse,
                        rawReply = text,
                    )
                } else try {
                    val element = structuredJson.parseToJsonElement(json)
                    try {
                        val value = structuredJson.decodeFromJsonElement(serializer, element)
                        val domainError = validator(value)
                        if (domainError == null) decoded = value
                        domainError?.let {
                            lastRawReply = text
                            StructuredValidation(
                                "domain validation failed: $it",
                                StructuredOutputFailure.Domain,
                                rawReply = text,
                            )
                        }
                    } catch (e: Exception) {
                        decodeError = e
                        lastField = structuredFieldOf(e)
                        lastRawReply = text
                        StructuredValidation(
                            cleanDecoderMessage(e.message),
                            StructuredOutputFailure.Schema,
                            field = lastField,
                            rawReply = text,
                        )
                    }
                } catch (e: Exception) {
                    decodeError = e
                    lastField = structuredFieldOf(e)
                    lastRawReply = text
                    StructuredValidation(
                        cleanDecoderMessage(e.message),
                        StructuredOutputFailure.Parse,
                        field = lastField,
                        rawReply = text,
                    )
                }
            },
        )
        val result = run(message, conversationId, context, structured, emit = null)
        val value = decoded ?: throw StructuredOutputException(
            "Structured output did not decode as ${serializer.descriptor.serialName}. " +
                "Inspect exception.kind and cause, simplify the type, or raise " +
                "structuredRepairAttempts.",
            decodeError,
            field = lastField,
            rawReply = lastRawReply,
        )
        return StructuredResult(value, result.usage, result.runId)
    }

    /**
     * Streams with per-run [context] and no conversation history; see
     * [invoke] for the `Agent<String>` overload trap.
     */
    public fun stream(message: String, context: C): Flow<AgentEvent> =
        stream(message, null, context)

    /** Streams one model call as chunks ending with usage and finish reason. */
    public fun stream(
        message: String,
        conversationId: String?,
        context: C,
    ): Flow<AgentEvent> = flow {
        coroutineScope {
            val events = Channel<AgentEvent>(Channel.BUFFERED)
            val producerFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val streamRunId = java.util.UUID.randomUUID().toString()
            val sequence = java.util.concurrent.atomic.AtomicLong(0)
            val producer = launch {
                try {
                    val result = run(
                        message,
                        conversationId,
                        context,
                        structured = null,
                        emit = { event ->
                            events.send(
                                event.stamped(streamRunId, sequence.getAndIncrement()),
                            )
                        },
                        runIdOverride = streamRunId,
                    )
                    events.send(
                        AgentEvent.Completed(result.text, result.usage, result.finishReason)
                            .stamped(streamRunId, sequence.getAndIncrement()),
                    )
                } catch (e: Throwable) {
                    producerFailure.set(e)
                } finally {
                    events.close()
                }
            }
            try {
                for (event in events) emit(event)
            } catch (e: Throwable) {
                producer.cancel()
                throw e
            }
            producer.join()
            producerFailure.get()?.let { throw it }
        }
    }

    /**
     * Experimental: runs [block] as plain Kotlin over managed operations.
     * This is the extraction seam strategies share with the built-in loop.
     */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        context: C,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = runScopeImpl(context, null, null, block)

    /**
     * Experimental: run scope backed by [executionStore] under the stable
     * [runId], so [KaitRunScope.durableStep] can resume across processes.
     */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        context: C,
        executionStore: ExecutionStore,
        runId: String,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = runScopeImpl(context, executionStore, runId, block)

    private suspend fun <T> runScopeImpl(
        context: C,
        executionStore: ExecutionStore?,
        durableRunId: String?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val id = durableRunId ?: java.util.UUID.randomUUID().toString()
        val usage = java.util.concurrent.atomic.AtomicReference(Usage())
        val modelCalls = runModelCalls(context)
        fun scopeUsage(): Usage = usage.updateAndGet { it + modelCalls.drain() }
        val step = java.util.concurrent.atomic.AtomicInteger(0)
        val toolIndex = java.util.concurrent.atomic.AtomicInteger(0)
        val scope = KaitRunScope<C>(
            runId = id,
            model = ManagedModel { messages ->
                val request = ModelRequest(
                    model = model,
                    messages = requestMessages(
                        messages, null, context,
                        AgentState(messages, step.get(), scopeUsage()),
                    ),
                    tools = toolSpecs,
                    step = step.getAndIncrement(),
                    temperature = temperature,
                )
                val (response, providerUsage) = callModel(request, context, emit = null)
                usage.updateAndGet { it + (providerUsage ?: response.usage ?: Usage()) }
                response
            },
            tools = ManagedTools { name, arguments ->
                executeTool(
                    ToolCall(
                        id = "scope-${java.util.UUID.randomUUID()}",
                        name = name,
                        arguments = arguments,
                    ),
                    context,
                    emit = null,
                    visibleTools = toolsByName.keys,
                    operationId = operationIdFor(id, step.get(), toolIndex.getAndIncrement()),
                )
            },
            usageOf = ::scopeUsage,
            modelCalls = modelCalls,
            durable = executionStore?.let { DurableRunState(it, id) },
        )
        val body: suspend () -> T = {
            try {
                withContext(KaitRun(id, modelCalls)) { scope.block() }
            } finally {
                modelCalls.close()
            }
        }
        if (timeout == null) return body()
        return try {
            withTimeout(timeout) { body() }
        } catch (e: TimeoutCancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            throw KaitTimeoutException(timeout)
        }
    }

    private fun runModelCalls(context: C): RunModelCalls = RunModelCalls { request ->
        val (response, providerUsage) = withContext(StreamEmission()) {
            callModel(request, context, emit = null, chain = retryMiddleware)
        }
        response to (providerUsage ?: response.usage ?: Usage())
    }

    private suspend fun run(
        message: String,
        conversationId: String?,
        context: C,
        structured: StructuredSpec?,
        emit: (suspend (AgentEvent) -> Unit)?,
        runIdOverride: String? = null,
    ): AgentResult {
        if (conversationId != null && checkpointer == null) {
            throw KaitConfigurationException(
                "KAIT-E210",
                "conversationId '$conversationId' was passed but no checkpointer " +
                    "is configured, so history would silently be lost. Set " +
                    "checkpointer = InMemoryCheckpointer() in createAgent { }, " +
                    "or pass conversationId = null for a stateless run.",
            )
        }
        val modelCalls = runModelCalls(context)
        val body: suspend () -> AgentResult = {
            if (conversationId != null && checkpointer != null) {
                threadLocks.withLock(conversationId) {
                    runLoop(message, conversationId, context, structured, emit, modelCalls)
                }
            } else {
                runLoop(message, conversationId, context, structured, emit, modelCalls)
            }
        }
        val run = KaitRun(runIdOverride ?: java.util.UUID.randomUUID().toString(), modelCalls)
        val scoped: suspend () -> AgentResult = {
            try {
                withContext(run) { body() }
            } finally {
                modelCalls.close()
            }
        }
        if (timeout == null) return scoped()
        return withTimeoutOrNull(timeout) { scoped() }
            ?: throw KaitTimeoutException(timeout)
    }

    private suspend fun runLoop(
        message: String,
        conversationId: String?,
        context: C,
        structured: StructuredSpec?,
        emit: (suspend (AgentEvent) -> Unit)?,
        modelCalls: RunModelCalls,
    ): AgentResult {
        val messages = ArrayList<Message>()
        var usage = Usage()
        var step = 0
        var repairsUsed = 0
        var reasksUsed = 0
        val discarded = mutableListOf<Message>()
        var repairStartMessage: Message? = null
        var lastStructuredError: String? = null
        val completedToolCalls = mutableListOf<String>()
        var historySize = 0

        fun visibleMessages(extraDiscarded: Message? = null): List<Message> =
            messages.filterIndexed { index, message ->
                message !== extraDiscarded &&
                    discarded.none { it === message } &&
                    !(index >= historySize && discarded.any { it == message })
            }

        fun countModelCalls() {
            usage += modelCalls.drain()
        }

        fun snapshot(): AgentState {
            countModelCalls()
            return AgentState(java.util.Collections.unmodifiableList(messages.toList()), step, usage)
        }

        fun adopt(state: AgentState, previous: AgentState) {
            countModelCalls()
            if (state.messages !== previous.messages) {
                messages.clear()
                messages.addAll(state.messages)
            }
            usage = Usage(
                maxOf(usage.inputTokens, state.usage.inputTokens),
                maxOf(usage.outputTokens, state.usage.outputTokens),
            )
        }

        var failure: Throwable? = null
        var result: AgentResult? = null
        var loadedVersion: Long? = null
        try {
            val history = if (conversationId != null && checkpointer != null) {
                when (val cp = checkpointer) {
                    is ConversationStoreCheckpointer -> cp.store.load(conversationId)
                        .also { loadedVersion = it.version }.messages
                    is InMemoryCheckpointer -> cp.loadVersioned(conversationId)
                        .also { loadedVersion = it.version }.messages
                    else -> cp.load(conversationId)
                }
            } else {
                emptyList()
            }
            messages.addAll(history)
            historySize = history.size
            messages.add(Message.User(message))
            for (mw in middleware) {
                val before = snapshot()
                adopt(mw.beforeAgent(before, context), before)
            }

            while (true) {
                if (step >= maxSteps) {
                    countModelCalls()
                    throw MaxStepsExceededException(
                        maxSteps, usage, visibleMessages(), completedToolCalls.toList(),
                    )
                }
                for (mw in middleware) {
                    countModelCalls()
                    val before = AgentState(
                        java.util.Collections.unmodifiableList(visibleMessages()),
                        step,
                        usage,
                    )
                    adopt(mw.beforeModel(before, context), before)
                    for (discardedMessage in discarded) {
                        if (messages.none { it === discardedMessage }) {
                            messages.add(discardedMessage)
                        }
                    }
                }

                val inRepair = repairStartMessage != null
                val request = ModelRequest(
                    model = model,
                    messages = requestMessages(
                        messages, structured?.schema, context, snapshot(),
                    ),
                    tools = if (inRepair) emptyList() else toolSpecs,
                    step = step,
                    temperature = temperature,
                    responseSchema = structured?.schema,
                    responseSchemaName = structured?.schemaName,
                )
                val priorAssistants = messages.filterIsInstance<Message.Assistant>()
                val visibleTools = java.util.concurrent.atomic.AtomicReference<Set<String>?>(null)
                val (response, providerUsage) = callModel(request, context, emit) { sent ->
                    val shown = sent.tools.map { it.name }.toSet()
                    visibleTools.updateAndGet { current -> current?.intersect(shown) ?: shown }
                }
                response.refusal?.takeIf { it.isNotBlank() }?.let {
                    throw ModelRefusalException(it)
                }
                messages.add(response.message)
                usage += providerUsage ?: response.usage ?: Usage()
                val preHookMessages = messages.toList()
                val turn = ModelTurn()
                for (mw in middleware.asReversed()) {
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
                if ((response.message.text.isNotBlank() || response.message.toolCalls.isNotEmpty()) &&
                    effectiveMessage.text.isBlank() && toolCalls.isEmpty() &&
                    turn.feedback == null
                ) {
                    throw KaitConfigurationException(
                        "KAIT-E122",
                        "afterModel deleted or blanked the model's answer, so the " +
                            "run would succeed with an empty reply. Keep an assistant " +
                            "message, rewrite its text, or call reask(feedback) to " +
                            "reject the answer explicitly.",
                    )
                }
                val feedback = turn.feedback
                if (feedback != null) {
                    if (emit != null && !streamOnlyAcceptedText) {
                        throw KaitConfigurationException(
                            "KAIT-E122",
                            "reask(feedback) was called on a stream, but the " +
                                "rejected text was already sent as tokens. Set " +
                                "streamOnlyAcceptedText = true in createAgent { } " +
                                "so text is sent only after afterModel accepts it, " +
                                "or use invoke instead of stream.",
                        )
                    }
                    if (reasksUsed >= maxReasks) {
                        throw AnswerRejectedException(
                            feedback, reasksUsed + 1,
                            visibleMessages(effectiveMessage),
                        )
                    }
                    reasksUsed++
                    val notExecuted = toolCalls.map { call ->
                        Message.ToolResult(
                            call.id,
                            "Not executed: the answer was rejected. " +
                                "Answer the feedback first.",
                            isError = true,
                        )
                    }
                    val ask = Message.User(feedback)
                    messages.addAll(notExecuted)
                    messages.add(ask)
                    discarded += effectiveMessage
                    discarded += notExecuted
                    discarded += ask
                    step++
                    continue
                }
                val lastMessage = messages.lastOrNull()
                if (lastMessage is Message.User &&
                    preHookMessages.none { it === lastMessage }
                ) {
                    throw KaitConfigurationException(
                        "KAIT-E122",
                        "afterModel left a user message after the model's answer; " +
                            "it would never be answered. Call reask(feedback) " +
                            "inside afterModel to ask the model again.",
                    )
                }
                if (emit != null && streamOnlyAcceptedText &&
                    effectiveMessage.text.isNotEmpty()
                ) {
                    emit(AgentEvent.Token(effectiveMessage.text))
                }
                if (toolCalls.isEmpty() || repairStartMessage != null ||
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
                        for (discardedMessage in discarded) {
                            var index = messages.indexOfLast { it === discardedMessage }
                            if (index < 0) {
                                index = messages.indices.lastOrNull { i ->
                                    i >= historySize && messages[i] == discardedMessage
                                } ?: -1
                            }
                            if (index >= historySize && messages[index] !== effectiveMessage) {
                                messages.removeAt(index)
                            }
                        }
                        val startMessage = repairStartMessage
                        if (startMessage != null) {
                            val finalIndex = messages.indices.lastOrNull { i ->
                                i >= historySize && messages[i] === effectiveMessage
                            } ?: messages.indices.lastOrNull { i ->
                                i >= historySize && messages[i] == effectiveMessage
                            } ?: -1
                            var start = messages.indexOfFirst { it === startMessage }
                            if (start < 0) {
                                start = messages.indices.firstOrNull { i ->
                                    i >= historySize && messages[i] == startMessage
                                } ?: -1
                            }
                            if (start >= historySize && finalIndex > start) {
                                messages.subList(start, finalIndex).clear()
                            }
                        }
                        result = AgentResult(
                            text = effectiveMessage.text,
                            messages = messages.toList(),
                            usage = usage,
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
                    lastStructuredError = validationError
                    if (repairsUsed >= structuredRepairAttempts) {
                        val domainReason = when (validation.kind) {
                            StructuredOutputFailure.Domain -> ": $validationError"
                            StructuredOutputFailure.Truncated ->
                                ": reply truncated (finishReason=LENGTH); raise the " +
                                    "provider max output tokens or shorten the prompt"
                            else -> ""
                        }
                        throw StructuredOutputException(
                            "Structured output for ${structured!!.typeName} failed " +
                                "validation after ${repairsUsed + 1} attempt(s)$domainReason. " +
                                "Inspect exception.causeKind, simplify the type, " +
                                "or raise structuredRepairAttempts.",
                            kind = StructuredOutputFailure.RepairsExhausted,
                            causeKind = validation.kind,
                            attempts = repairsUsed + 1,
                            field = validation.field,
                            rawReply = validation.rawReply,
                        )
                    }
                    repairsUsed++
                    if (repairStartMessage == null) {
                        repairStartMessage = effectiveMessage
                    }
                    val repairPrompt = Message.User(repairMessage(validation))
                    messages.add(repairPrompt)
                    discarded += effectiveMessage
                    discarded += repairPrompt
                    continue
                }

                if (step >= maxSteps - 1 && response.finishReason != FinishReason.Length) {
                    countModelCalls()
                    throw MaxStepsExceededException(
                        maxSteps, usage, visibleMessages(), completedToolCalls.toList(),
                    )
                }
                val toolResults = if (response.finishReason == FinishReason.Length) {
                    toolCalls.map { call ->
                        toolError(
                            call,
                            "Model output was truncated (finishReason=LENGTH) during " +
                                "tool call '${call.name}', so it was not executed. " +
                                "Call the tool again with complete arguments.",
                            emit,
                        )
                    }
                } else {
                    executeTools(toolCalls, context, emit, visibleTools.get(), step)
                }
                completedToolCalls += toolCalls.map { it.name }
                for (toolResult in toolResults) {
                    messages.add(
                        Message.ToolResult(
                            toolCallId = toolResult.toolCallId,
                            text = toolResult.text,
                            isError = toolResult.isError,
                        ),
                    )
                }
                step++
            }
        } catch (e: Throwable) {
            failure = e
        }

        countModelCalls()
        val timedOut = failure is TimeoutCancellationException &&
            timeout != null && !currentCoroutineContext().isActive
        val run = currentCoroutineContext()[KaitRun]
        var commitFailure: Throwable? = null
        var committedResult: AgentResult? = null
        if (failure == null) {
            committedResult = result!!.copy(
                messages = messages.toList(),
                usage = usage,
                runId = run?.id ?: "",
                providerAttempts = run?.providerAttemptCount() ?: 0,
            )
            if (conversationId != null && checkpointer != null) {
                try {
                    when (val cp = checkpointer) {
                        is ConversationStoreCheckpointer ->
                            cp.store.save(conversationId, committedResult.messages, loadedVersion!!)
                        is InMemoryCheckpointer ->
                            cp.saveVersioned(conversationId, committedResult.messages, loadedVersion!!)
                        else -> cp.save(conversationId, committedResult.messages)
                    }
                } catch (e: CancellationException) {
                    commitFailure = e
                } catch (e: ConversationVersionConflictException) {
                    commitFailure = e
                } catch (e: Exception) {
                    commitFailure = CheckpointException(
                        committedResult,
                        "Run completed but saving history for thread '$conversationId' failed: " +
                            "${e.message}. The outcome is uncertain: tools may already " +
                            "have run, so it is not safe to rerun the request blindly. " +
                            "The answer is in exception.result; fix the checkpointer " +
                            "before the next run on this thread.",
                        e,
                    )
                }
            }
        }
        var end: RunEnd = when {
            commitFailure != null -> RunEnd.Failed(commitFailure)
            failure == null -> RunEnd.Completed(committedResult!!)
            timedOut -> RunEnd.Failed(KaitTimeoutException(timeout!!))
            failure is CancellationException -> RunEnd.Cancelled
            else -> RunEnd.Failed(failure)
        }
        var afterFailure: Throwable? = null
        withContext(NonCancellable) {
            val cleanup: suspend () -> Unit = {
                for (mw in middleware.asReversed()) {
                    try {
                        val before = snapshot()
                        val hookEnd = afterFailure?.let { RunEnd.Failed(it) } ?: end
                        val replacement = mw.afterAgent(before, hookEnd, context)
                        if (hookEnd is RunEnd.Completed) adopt(replacement, before)
                    } catch (e: TimeoutCancellationException) {
                        if (!currentCoroutineContext().isActive) throw e
                        val hookFailure = IllegalStateException(
                            "afterAgent hook timed out or was cancelled: ${e.message}. " +
                                "Bound cleanup with cleanupTimeout instead of " +
                                "withTimeout inside the hook.",
                            e,
                        )
                        val existing = afterFailure
                        if (existing == null) {
                            afterFailure = hookFailure
                        } else {
                            existing.addSuppressed(hookFailure)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val existing = afterFailure
                        if (existing == null) {
                            afterFailure = e
                        } else {
                            existing.addSuppressed(e)
                        }
                    }
                }
            }
            if (cleanupTimeout == null) {
                cleanup()
            } else if (withTimeoutOrNull(cleanupTimeout) { cleanup() } == null) {
                val timeoutFailure = CleanupTimeoutException(cleanupTimeout)
                val existing = afterFailure
                if (existing == null) {
                    afterFailure = timeoutFailure
                } else {
                    existing.addSuppressed(timeoutFailure)
                }
            }
        }

        if (failure != null) {
            afterFailure?.let { failure.addSuppressed(it) }
            throw failure
        }
        if (commitFailure != null) {
            afterFailure?.let { commitFailure.addSuppressed(it) }
            throw commitFailure
        }
        if (afterFailure != null) throw afterFailure

        val completedResult = committedResult!!
        val lastAssistant = messages.filterIsInstance<Message.Assistant>().lastOrNull()
        val resultAssistant = completedResult.messages
            .filterIsInstance<Message.Assistant>()
            .lastOrNull()
        val finalText = when {
            lastAssistant == null -> ""
            lastAssistant === resultAssistant -> completedResult.text
            completedResult.messages.any { it === lastAssistant } -> ""
            else -> lastAssistant.text
        }
        if (completedResult.text.isNotBlank() && finalText.isBlank()) {
            throw KaitConfigurationException(
                "KAIT-E122",
                "afterAgent deleted or blanked the completed answer, so the " +
                    "run would succeed with an empty reply. Keep an assistant " +
                    "message or rewrite it to non-blank text; use a guardrail " +
                    "or reask(feedback) to reject an answer explicitly. " +
                    "History was already committed before afterAgent hooks, " +
                    "so the committed answer remains in saved history.",
            )
        }
        countModelCalls()
        val finalResult = completedResult.copy(
            text = finalText,
            messages = messages.toList(),
            usage = usage,
            runId = run?.id ?: "",
            providerAttempts = run?.providerAttempts?.get() ?: 0,
        )
        return finalResult
    }

    private suspend fun requestMessages(
        messages: List<Message>,
        responseSchema: kotlinx.serialization.json.JsonObject?,
        context: C,
        state: AgentState,
    ): List<Message> {
        val prefix = mutableListOf<Message>()
        if (systemPrompt != null) prefix.add(Message.System(systemPrompt))
        dynamicSystemPrompt?.invoke(context, state)
            ?.takeIf { it.isNotBlank() }
            ?.let { prefix.add(Message.System(it)) }
        if (responseSchema != null) {
            prefix.add(
                Message.System(
                    "Reply with only a JSON object matching this JSON schema, " +
                        "no other text: $responseSchema",
                ),
            )
        }
        return if (prefix.isEmpty()) messages.toList() else prefix + messages
    }

    private suspend fun callModel(
        request: ModelRequest,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        chain: List<AgentMiddleware<C>> = middleware,
        onSent: (ModelRequest) -> Unit = {},
    ): Pair<ModelResponse, Usage?> {
        val providerUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        val lastProviderUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        var handler: suspend (ModelRequest) -> ModelResponse = { req ->
            onSent(req)
            currentCoroutineContext()[BudgetScope]?.meters?.forEach { it.check() }
            val run = currentCoroutineContext()[KaitRun]
            if (run != null && run.providerAttempts.incrementAndGet() > maxProviderAttempts) {
                throw LimitExceededException(
                    "Provider attempt limit of $maxProviderAttempts reached for " +
                        "this run (retries included). Raise maxProviderAttempts " +
                        "in createAgent { } or reduce retries.",
                )
            }
            val bound = modelCallTimeout
            val response = if (emit != null) {
                collectStream(req, emit, bound)
            } else if (bound == null) {
                req.model.complete(req)
            } else {
                withTimeoutOrNull(bound) { req.model.complete(req) }
                    ?: throw KaitTimeoutException(bound, perModelCall = true)
            }
            response.usage?.let { reported ->
                lastProviderUsage.set(reported)
                providerUsage.updateAndGet { current -> (current ?: Usage()) + reported }
            }
            currentCoroutineContext()[BudgetScope]?.meters?.forEach { meter ->
                meter.charge(
                    response.usage ?: Usage(
                        TokenEstimator.Approximate.estimate(req.messages),
                        TokenEstimator.Approximate.estimate(listOf(response.message)),
                    ),
                )
            }
            response
        }
        for (mw in chain.asReversed()) {
            val next = handler
            handler = { req ->
                onSent(req)
                mw.wrapModelCall(req, context, next)
            }
        }
        val response = if (emit == null) {
            handler(request)
        } else {
            withContext(StreamEmission()) { handler(request) }
        }
        val summed = providerUsage.get()
        val total = if (summed == null) {
            response.usage
        } else {
            val last = lastProviderUsage.get() ?: Usage()
            val returned = response.usage ?: Usage()
            summed + Usage(
                maxOf(0, returned.inputTokens - last.inputTokens),
                maxOf(0, returned.outputTokens - last.outputTokens),
            )
        }
        return response to total
    }

    private suspend fun collectStream(
        request: ModelRequest,
        emit: suspend (AgentEvent) -> Unit,
        bound: Duration?,
    ): ModelResponse {
        val text = StringBuilder()
        val refusal = StringBuilder()
        var toolCalls: List<ToolCall> = emptyList()
        var usage: Usage? = null
        var finishReason = FinishReason.Stop
        val chunks = Channel<ModelChunk>(Channel.BUFFERED)
        coroutineScope {
            val producer = launch {
                try {
                    request.model.stream(request).collect { chunks.send(it) }
                    chunks.close()
                } catch (e: Throwable) {
                    chunks.close(e)
                }
            }
            try {
                while (true) {
                    val received = if (bound == null) {
                        chunks.receiveCatching()
                    } else {
                        withTimeoutOrNull(bound) { chunks.receiveCatching() }
                            ?: throw KaitTimeoutException(bound, perModelCall = true)
                    }
                    received.exceptionOrNull()?.let { throw it }
                    val chunk = received.getOrNull() ?: break
                    if (chunk.textDelta.isNotEmpty()) {
                        text.append(chunk.textDelta)
                        if (!streamOnlyAcceptedText) {
                            currentCoroutineContext()[StreamEmission]?.emitted?.set(true)
                            emit(AgentEvent.Token(chunk.textDelta))
                        }
                    }
                    chunk.refusalDelta?.let { refusal.append(it) }
                    if (chunk.toolCalls.isNotEmpty()) toolCalls = chunk.toolCalls
                    if (chunk.usage != null) usage = chunk.usage
                    if (chunk.finishReason != null) finishReason = chunk.finishReason
                }
            } finally {
                producer.cancel()
            }
        }
        if (toolCalls.isNotEmpty() && finishReason == FinishReason.Stop) {
            finishReason = FinishReason.ToolCalls
        }
        return ModelResponse(
            Message.Assistant(text.toString(), toolCalls),
            usage,
            finishReason,
            refusal = refusal.toString().takeIf { it.isNotEmpty() },
        )
    }

    private suspend fun executeTools(
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visibleTools: Set<String>? = null,
        step: Int = 0,
    ): List<ToolResult> {
        val runId = currentCoroutineContext()[KaitRun]?.id ?: ""
        fun operationId(index: Int): String = operationIdFor(runId, step, index)
        if (calls.size == 1) {
            return listOf(
                executeTool(calls.single(), context, emit, visibleTools, operationId(0)),
            )
        }
        val emitMutex = Mutex()
        val guardedEmit: (suspend (AgentEvent) -> Unit)? = emit?.let { target ->
            { event: AgentEvent -> emitMutex.withLock { target(event) } }
        }
        val semaphore = Semaphore(maxParallelTools)
        val results = ArrayList<ToolResult>(calls.size)
        var index = 0
        while (index < calls.size) {
            val tool = toolsByName[calls[index].name]
            val groupKind = when {
                tool == null -> 0
                !tool.writes -> 1
                tool.parallel -> 2
                else -> 0
            }
            var end = index + 1
            if (groupKind != 0) {
                while (end < calls.size) {
                    val next = toolsByName[calls[end].name]
                    val nextKind = when {
                        next == null -> 0
                        !next.writes -> 1
                        next.parallel -> 2
                        else -> 0
                    }
                    if (nextKind != groupKind) break
                    end++
                }
            }
            val group = calls.subList(index, end)
            results += if (group.size == 1) {
                listOf(
                    executeTool(
                        group.single(), context, guardedEmit, visibleTools, operationId(index),
                    ),
                )
            } else {
                coroutineScope {
                    group.mapIndexed { offset, call ->
                        async {
                            semaphore.withPermit {
                                executeTool(
                                    call, context, guardedEmit, visibleTools,
                                    operationId(index + offset),
                                )
                            }
                        }
                    }.awaitAll()
                }
            }
            index = end
        }
        return results
    }

    private suspend fun executeTool(
        call: ToolCall,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visibleTools: Set<String>? = null,
        operationId: String = "",
    ): ToolResult {
        if (call.argumentsError != null) {
            return toolError(
                call,
                "Arguments for tool '${call.name}' were not valid JSON " +
                    "(${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema.",
                emit,
            )
        }
        val tool = toolsByName[call.name]
            ?: return toolError(call, "Unknown tool '${call.name}'.", emit)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        if (visibleTools != null && call.name !in visibleTools) {
            val denial = ToolDeniedException(
                call.name,
                "tool '${call.name}' was not offered in the model request at this step",
            )
            for (mw in middleware) {
                mw.onToolRejected(ToolCallRequest(call, tool, operationId = operationId), denial, context)
            }
            val rejected = finishTool(
                call, emit,
                ToolResult(
                    call.id, GateDenial(denial).text, isError = true,
                    outcome = ToolCallOutcome.Rejected,
                ),
            )
            if (throwOnToolError) throw denial
            return rejected
        }

        var approved: ToolCallRequest? = null
        val handlerCalled = java.util.concurrent.atomic.AtomicBoolean(false)
        val handlerClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        var handler: suspend (ToolCallRequest) -> ToolResult = { req ->
            if (handlerClosed.get()) {
                throw KaitConfigurationException(
                    "KAIT-E120",
                    "wrapToolCall handler for tool '${call.name}' was called " +
                        "after the tool call finished, so the tool was not " +
                        "executed. Call handler during wrapToolCall, not later.",
                )
            }
            if (!handlerCalled.compareAndSet(false, true)) {
                throw KaitConfigurationException(
                    "KAIT-E120",
                    "wrapToolCall called its handler more than once for tool " +
                        "'${call.name}', so the tool was not executed again. " +
                        "Call handler once; declare retries with the tool retry policy.",
                )
            }
            val gate = approved ?: throw KaitConfigurationException(
                "KAIT-E120",
                "wrapToolCall handler for tool '${call.name}' was called " +
                    "before the policy gate approved it, so the tool was not " +
                    "executed. Call handler during wrapToolCall, not later.",
            )
            if (req != gate) {
                throw KaitConfigurationException(
                    "KAIT-E119",
                    "Tool '${call.name}' was changed after the policy gate " +
                        "approved it, so it was not executed. Rewrite tool " +
                        "arguments in afterModel, before the gate runs.",
                )
            }
            try {
                ToolResult(call.id, executeWithRetry(gate, context))
            } catch (e: TimeoutCancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (tool.writes) {
                    val unknown = UnknownToolOutcomeException(
                        call.name, gate.idempotencyKey, cause = e,
                    )
                    if (throwOnToolError) throw unknown
                    ToolResult(
                        call.id, "Error: ${unknown.message}", isError = true,
                        outcome = ToolCallOutcome.Unknown,
                    )
                } else if (throwOnToolError) {
                    throw ToolException(
                        call.name,
                        "Tool '${call.name}' timed out: ${e.message}",
                        e,
                    )
                } else {
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' timed out (${e.message}). " +
                            "Retry with a narrower request or raise the tool timeout.",
                        isError = true,
                    )
                }
            } catch (e: UnknownToolOutcomeException) {
                if (throwOnToolError) throw e
                ToolResult(
                    call.id, "Error: ${e.message}", isError = true,
                    outcome = ToolCallOutcome.Unknown,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: ToolDeniedException) {
                if (throwOnToolError) throw e
                ToolResult(
                    call.id, "Error: tool call denied: ${e.reason}", isError = true,
                    outcome = ToolCallOutcome.Rejected,
                )
            } catch (e: Exception) {
                if (throwOnToolError) {
                    throw if (e is ToolException) e
                    else ToolException(call.name, "Tool '${call.name}' failed: ${e.message}", e)
                }
                ToolResult(call.id, "Error: ${e.message ?: e::class.simpleName}", isError = true)
            }
        }
        for (mw in middleware.asReversed()) {
            val next = handler
            handler = { req -> mw.wrapToolCall(req, context, next) }
        }
        val runId = currentCoroutineContext()[KaitRun]?.id ?: ""
        val request = ToolCallRequest(call, tool, runId, operationId = operationId)
        val result = try {
            val (gatedRequest, denial) = enforcePolicyGate(request, tool, context)
            if (denial != null) {
                for (mw in middleware) mw.onToolRejected(request, denial.exception, context)
                if (throwOnToolError) throw denial.exception
                return finishTool(call, emit, ToolResult(
                    call.id, denial.text, isError = true,
                    outcome = ToolCallOutcome.Rejected,
                ))
            }
            approved = gatedRequest
            try {
                handler(gatedRequest)
            } finally {
                handlerClosed.set(true)
            }
        } catch (e: Throwable) {
            val outcome = when {
                e is UnknownToolOutcomeException -> ToolCallOutcome.Unknown
                e is CancellationException && tool.writes -> ToolCallOutcome.Unknown
                e is CancellationException -> ToolCallOutcome.Cancelled
                e is ToolDeniedException ->
                    ToolCallOutcome.Rejected
                else -> ToolCallOutcome.Failed
            }
            withContext(NonCancellable) {
                emit?.invoke(
                    AgentEvent.ToolFinished(
                        call.id, call.name,
                        "Error: ${e.message ?: e::class.simpleName}",
                        isError = true, outcome = outcome,
                    ),
                )
            }
            throw e
        }
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, result.text, result.isError, result.outcome,
            ),
        )
        return result
    }

    private suspend fun executeWithRetry(
        request: ToolCallRequest,
        context: C,
    ): String {
        suspend fun once(): String = try {
            request.tool.execute(
                request.arguments, context, request.idempotencyKey,
            )
        } catch (e: ToolException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnknownToolOutcomeException) {
            throw e
        } catch (e: ToolDeniedException) {
            throw e
        } catch (e: KaitConfigurationException) {
            throw e
        } catch (e: Exception) {
            if (request.tool.writes) {
                throw UnknownToolOutcomeException(
                    request.name, request.idempotencyKey, cause = e,
                )
            }
            throw e
        }
        val policy = (request.tool.retry as? ToolRetryPolicy.Transient)
            ?.takeIf { !request.tool.writes || request.declaredIdempotencyKey != null }
            ?: return once()
        var attempt = 0
        while (true) {
            attempt++
            try {
                return once()
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownToolOutcomeException) {
                throw e
            } catch (e: ToolDeniedException) {
                throw e
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: Exception) {
                if (e is ToolException &&
                    e.cause is kotlinx.serialization.SerializationException
                ) {
                    throw e
                }
                if (attempt >= policy.maxAttempts) throw e
                delay(policy.initialBackoff * attempt)
            }
        }
    }

    private suspend fun enforcePolicyGate(
        request: ToolCallRequest,
        tool: Tool,
        context: C,
    ): Pair<ToolCallRequest, GateDenial?> {
        try {
            tool.guard?.invoke(request.arguments, context)?.let {
                return request to GateDenial(it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ToolException) {
            return request to GateDenial(e)
        }
        val declaredKey = try {
            tool.idempotencyKeyOf?.invoke(request.arguments, context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return request to GateDenial(
                ToolException(
                    request.name,
                    e.message ?: "Invalid tool arguments.",
                    e,
                ),
            )
        }
        if (declaredKey != null && declaredKey.isBlank()) {
            return request to GateDenial(
                KaitConfigurationException(
                    "KAIT-E118",
                    "Write tool '${request.name}' produced a blank idempotency " +
                        "key, so it was not executed. Return a stable, non-blank " +
                        "key from idempotencyKey { input, context -> ... } for " +
                        "the same logical write.",
                ),
            )
        }
        val gated = request.copy(declaredIdempotencyKey = declaredKey)
        for (restriction in restrictions) {
            val decision = try {
                restriction.restrict(gated, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolDecision.Deny(
                    "restriction '${restriction.name}' failed " +
                        "(${e.message ?: e.javaClass.simpleName}); restrictions fail closed",
                )
            }
            if (decision is ToolDecision.Deny) {
                return gated to GateDenial(ToolDeniedException(gated.name, decision.reason, restriction.name))
            }
        }
        return gated to null
    }

    private suspend fun finishTool(
        call: ToolCall,
        emit: (suspend (AgentEvent) -> Unit)?,
        result: ToolResult,
    ): ToolResult {
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, result.text, result.isError, result.outcome,
            ),
        )
        return result
    }

    private suspend fun toolError(
        call: ToolCall,
        message: String,
        emit: (suspend (AgentEvent) -> Unit)?,
    ): ToolResult {
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, message, isError = true,
                outcome = ToolCallOutcome.Rejected,
            ),
        )
        if (throwOnToolError) throw ToolException(call.name, message)
        return ToolResult(
            call.id, "Error: $message", isError = true,
            outcome = ToolCallOutcome.Rejected,
        )
    }
}

private class GateDenial(
    val exception: KaitException,
    val text: String = if (exception is ToolDeniedException) {
        "Error: tool call denied: ${exception.reason}"
    } else {
        "Error: ${exception.message}"
    },
)

private class StructuredValidation(
    val error: String,
    val kind: StructuredOutputFailure,
    val field: String? = null,
    val rawReply: String? = null,
)

internal fun cleanDecoderMessage(message: String?): String {
    val cleaned = (message ?: "the reply could not be decoded")
        .substringBefore("\nJSON input:")
        .replace(Regex("""\s*Use '[^']*' in 'Json \{\}' builder[^.]*\."""), "")
        .lines()
        .filterNot { line ->
            listOf(
                "ignoreUnknownKeys", "JsonIgnoreUnknownKeys", "coerceInputValues",
                "allowTrailingComma", "Json {}",
            ).any { it in line }
        }
        .joinToString("\n")
        .trim()
    return cleaned.ifEmpty { "the reply could not be decoded" }
}

private fun structuredFieldOf(error: Exception): String? {
    if (error is kotlinx.serialization.MissingFieldException) {
        error.missingFields.firstOrNull()?.let { return it }
    }
    val message = error.message ?: return null
    Regex("""unknown key '([^']+)'(?: at path: \$((?:\.[A-Za-z_][A-Za-z0-9_]*|\[\d+])*))?""")
        .find(message)?.let { match ->
            val parent = match.groupValues[2].removePrefix(".")
            return if (parent.isEmpty()) match.groupValues[1] else "$parent.${match.groupValues[1]}"
        }
    Regex("""at path: \$((?:\.[A-Za-z_][A-Za-z0-9_]*|\[\d+])+)""")
        .find(message)?.let { return it.groupValues[1].removePrefix(".") }
    return Regex("""[Ff]ield '([^']+)'""").find(message)?.groupValues?.get(1)
}

private class StructuredSpec(
    val schema: kotlinx.serialization.json.JsonObject,
    val schemaName: String,
    val typeName: String,
    val validate: (String) -> StructuredValidation?,
)

private val schemaCache =
    java.util.concurrent.ConcurrentHashMap<String, kotlinx.serialization.json.JsonObject>()

private val structuredJson = Json

private fun extractJsonObject(text: String): String? {
    val range = jsonObjectRange(text, 0) ?: return null
    return text.substring(range)
}

private fun hasSecondJsonObject(text: String): Boolean {
    val first = jsonObjectRange(text, 0) ?: return false
    var i = first.last + 1
    while (i < text.length) {
        if (text[i] != '{') {
            i++
            continue
        }
        val candidate = jsonObjectRange(text, i, requireBalanced = true) ?: return false
        val parsed = runCatching {
            structuredJson.parseToJsonElement(text.substring(candidate))
        }.getOrNull()
        if (parsed is kotlinx.serialization.json.JsonObject) return true
        i = candidate.last + 1
    }
    return false
}

private fun jsonObjectRange(
    text: String,
    from: Int,
    requireBalanced: Boolean = false,
): IntRange? {
    val start = text.indexOf('{', from)
    if (start < 0) return null
    var depth = 0
    var inString = false
    var escaped = false
    for (i in start until text.length) {
        val ch = text[i]
        when {
            escaped -> escaped = false
            inString && ch == '\\' -> escaped = true
            ch == '"' -> inString = !inString
            !inString && ch == '{' -> depth++
            !inString && ch == '}' -> {
                depth--
                if (depth == 0) return start..i
            }
        }
    }
    return if (requireBalanced) null else start until text.length
}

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

private class ThreadLocks {
    private class Entry {
        val mutex = Mutex()
        var refs = 0
    }

    private val entries = HashMap<String, Entry>()

    suspend fun <T> withLock(conversationId: String, block: suspend () -> T): T {
        val entry = synchronized(entries) {
            entries.getOrPut(conversationId) { Entry() }.also { it.refs++ }
        }
        try {
            return entry.mutex.withLock { block() }
        } finally {
            synchronized(entries) {
                if (--entry.refs == 0) entries.remove(conversationId, entry)
            }
        }
    }
}

/** Agent without typed context, for the common case. */
public class SimpleAgent internal constructor(
    config: AgentConfig<Unit>,
) : Agent<Unit>(config) {
    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
    public suspend fun invoke(message: String, conversationId: String? = null): AgentResult =
        invoke(message, conversationId, Unit)

    @JvmName("invokeStructuredValueSimple")
    /** Runs one turn and returns the final result; failures throw [KaitException] subtypes. */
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

    /** Streams one model call as chunks ending with usage and finish reason. */
    public fun stream(message: String, conversationId: String? = null): Flow<AgentEvent> =
        stream(message, conversationId, Unit)

    /** Experimental: plain Kotlin over managed operations; see [Agent.runScope]. */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = runScope(Unit, block)

    /** Experimental: store-backed run scope; see [Agent.runScope]. */
    @ExperimentalKaitApi
    public suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = runScope(Unit, executionStore, runId, block)
}
