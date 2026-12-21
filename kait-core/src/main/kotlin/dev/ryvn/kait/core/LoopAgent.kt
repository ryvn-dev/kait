@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentCalls
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.AnswerRejectedException
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.CleanupTimeoutException
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelRefusalException
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RunBudget
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.StructuredCheck
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.StructuredOutputException
import dev.ryvn.kait.StructuredOutputFailure
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.TokenPricing
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolRestriction
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnEvent
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.WriteCallRecorder
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal class LoopAgent<C>(
    private val spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
) : Agent<C>(), AgentCalls<C> {
    override val calls: AgentCalls<C> get() = this

    private val model: ChatModel = spec.model
    private val systemPrompt: String? = spec.systemPrompt
    private val dynamicSystemPrompt = spec.dynamicSystemPrompt
    private val tools: List<Tool> = spec.tools
    private val restrictions: List<ToolRestriction<C>> = spec.restrictions
    private val checkpointer: Checkpointer? = spec.checkpointer
    private val maxSteps: Int = spec.maxSteps
    private val maxParallelTools: Int = spec.maxParallelTools
    private val timeout: Duration? = spec.timeout
    private val temperature: Double? = spec.temperature
    private val throwOnToolError: Boolean = spec.throwOnToolError
    private val toolErrorText: (String, Throwable) -> String = spec.toolErrorText
    private val onToolError: ((String, Throwable) -> Unit)? = spec.onToolError

    /** Reports a tool call whose failure the model reads: the hook, or else one WARN line unless [logged] already. */
    private fun reportToolFailure(runId: String, tool: String, error: Throwable, logged: Boolean) {
        val hook = onToolError
        if (hook != null) hook(tool, error) else if (!logged) logToolFailure(runId, tool, error)
    }
    private val structuredRepairAttempts: Int = spec.structuredRepairAttempts
    private val maxReasks: Int = spec.maxReasks
    private val streamOnlyAcceptedText: Boolean = spec.streamOnlyAcceptedText
    private val cleanupTimeout: Duration? = spec.cleanupTimeout
    private val maxProviderAttempts: Int = spec.maxProviderAttempts
    private val modelCallTimeout: Duration? = spec.modelCallTimeout
    private val toolSpecs: List<ToolSpec> = tools.map { it.spec }
    private val toolsByName: Map<String, Tool> = tools.associateBy { it.name }
    private val retryMiddleware: List<AgentMiddleware<C>> = middleware.filter { it is RetryMiddleware<*> }
    private val threadLocks = ThreadLocks()
    private val executionStore: ExecutionStore? = spec.executionStore

    @ExperimentalKaitApi
    override fun manifest(): JsonObject = spec.manifest(middleware)

    override suspend fun invoke(
        message: String,
        context: C,
        conversationId: String?,
    ): AgentResult =
        run(message, conversationId, context, structured = null, emit = null)

    @ExperimentalKaitApi
    override suspend fun <T> invokeStructuredOutput(
        message: String,
        context: C,
        output: StructuredOutput<T>,
        conversationId: String?,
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
        val result = run(message, conversationId, context, structured, emit = null)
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
                        val result = run(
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
    ): T = runScopeImpl(context, null, null, events, block)

    @ExperimentalKaitApi
    override suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: C,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T = runScopeImpl(context, executionStore, runId, events, block)

    private suspend fun <T> runScopeImpl(
        context: C,
        executionStore: ExecutionStore?,
        durableRunId: String?,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val id = durableRunId ?: java.util.UUID.randomUUID().toString()
        val emit: (suspend (AgentEvent) -> Unit)? = events?.let { collect ->
            val stamper = AgentEventStamper(id)
            val delivering = Mutex()
            val deliver: suspend (AgentEvent) -> Unit = { event -> delivering.withLock { collect(stamper.stamp(event)) } }
            deliver
        }
        val tokens = AtomicReference(TokenTotals())
        val modelCalls = runModelCalls(context)
        fun scopeUsage(): Usage {
            val drained = modelCalls.drain()
            return tokens.updateAndGet { it + drained }.usage
        }
        val step = java.util.concurrent.atomic.AtomicInteger(0)
        val offered = java.util.concurrent.ConcurrentHashMap<Int, Set<String>>()
        val cutOff = java.util.concurrent.ConcurrentHashMap<Int, Set<String>>()
        val operationIds = OperationIds()
        val coroutines = ScopeCoroutines(id)
        val durable = executionStore?.let { DurableRunState(it, id) }
        val hooks = object : ScopeHooks {
            override suspend fun <R> run(block: suspend () -> R): R = scopeRun(context, step, ::scopeUsage, block)
        }
        val scope = LoopRunScope<C>(
            runId = id,
            model = managedModelPort(coroutines) { portRequest, chunks ->
                scopeModelCall(portRequest, chunks, emit, context, step, offered, cutOff, ::scopeUsage) { spent ->
                    tokens.updateAndGet { it + spent }
                }
            },
            tools = managedToolPort(toolSpecs, coroutines) { call, callStep, index ->
                val inStep = currentCoroutineContext()[DurableStepElement]?.takeIf { it.state === durable }
                val operationId = OperationId.ToolCall(id, callStep, index, inStep?.step).encoded
                operationIds.claim(operationId, call)
                executeTool(
                    call,
                    context,
                    emit = emit,
                    visibleTools = offered[callStep] ?: toolsByName.keys,
                    operationId = operationId,
                    throwErrors = false,
                    fromTruncatedReply = cutOff[callStep]?.contains(call.id) == true,
                    recordInterrupted = true,
                    refuseUndeclaredWrite = durable != null && inStep == null,
                )
            },
            usageOf = ::scopeUsage,
            modelCalls = modelCalls,
            durable = durable,
            approvalCalls = ApprovalCalls(approvalLease(timeout)) { call, beforeRun ->
                executeTool(
                    call, context, emit = null, visibleTools = toolsByName.keys,
                    operationId = call.id, throwErrors = false, beforeRun = beforeRun,
                )
            },
            hooks = hooks,
        )
        val body: suspend () -> T = {
            try {
                withContext(LoopRun(id, modelCalls, tokens = tokens)) {
                    coroutines.open(coroutineContext.job)
                    hooks.run { scope.block() }
                }
            } finally {
                coroutines.close()
                modelCalls.close()
            }
        }
        return withRunDeadline(timeout, body)
    }

    /**
     * Runs [block] as one run of a run scope, the way the loop runs around a conversation: every beforeAgent hook in
     * registration order, then [block], then every afterAgent hook with how it ended. A scope has no conversation, so
     * the hooks see no messages, the scope's step counter and its usage so far, and a state they return is not used.
     * A beforeAgent failure skips [block]; an afterAgent failure fails a completed scope and is suppressed into a
     * failed one.
     */
    private suspend fun <T> scopeRun(
        context: C,
        step: AtomicInteger,
        usageOf: () -> Usage,
        block: suspend () -> T,
    ): T {
        fun snapshot(): AgentState = AgentState(emptyList(), step.get(), usageOf())
        var failure: Throwable? = null
        var value: T? = null
        try {
            for (mw in middleware) mw.beforeAgent(snapshot(), context)
            value = block()
        } catch (e: Throwable) {
            failure = e
        }
        val coroutine = currentCoroutineContext()
        val expiredAfter = coroutine[RunDeadline]?.expiredAfter
        val run = coroutine[KaitRun]
        val end = when {
            failure == null -> RunEnd.Completed(
                AgentResult("", emptyList(), usageOf(), FinishReason.Stop)
                    .withRunId(run?.runId ?: "")
                    .withProviderAttempts(run?.providerAttemptCount() ?: 0),
            )
            failure is TimeoutCancellationException && expiredAfter != null && !coroutine.isActive ->
                RunEnd.Failed(KaitTimeoutException(expiredAfter))
            failure is CancellationException -> RunEnd.Cancelled
            else -> RunEnd.Failed(failure)
        }
        val afterFailure = afterAgentHooks(end, context, ::snapshot) { _, _ -> }
        if (failure != null) {
            afterFailure?.let { failure.addSuppressed(it) }
            throw failure
        }
        if (afterFailure != null) throw afterFailure
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    /**
     * One model call of a run scope's managed port, between the beforeModel and afterModel hooks as in the loop. The
     * hooks see the port request's messages, the call's step and the scope's usage; beforeModel's messages are sent,
     * and afterModel's last new assistant message is returned. A reask asks again within the same call and step,
     * running beforeModel again first. On a stream, [chunks] gets the text as it arrives (or, with
     * streamOnlyAcceptedText, the accepted text after afterModel), then one chunk with the tool calls, usage, finish
     * reason and refusal; [emit] gets the same text as [AgentEvent.Token]s.
     */
    private suspend fun scopeModelCall(
        portRequest: ModelPortRequest,
        chunks: (suspend (ModelChunk) -> Unit)?,
        emit: (suspend (AgentEvent) -> Unit)?,
        context: C,
        step: AtomicInteger,
        offered: java.util.concurrent.ConcurrentHashMap<Int, Set<String>>,
        cutOff: java.util.concurrent.ConcurrentHashMap<Int, Set<String>>,
        usageOf: () -> Usage,
        record: (Usage) -> Unit,
    ): ModelResponse {
        var messages = portRequest.messages
        val discarded = mutableListOf<Message>()
        var callStep: Int? = null
        var reasksUsed = 0
        while (true) {
            for (mw in middleware) {
                messages = mw.beforeModel(AgentState(messages, callStep ?: step.get(), usageOf()), context).messages
            }
            val thisStep = callStep ?: step.getAndIncrement().also { callStep = it }
            val request = ModelRequest(
                model = model,
                messages = requestMessages(messages, null, context, AgentState(messages, thisStep, usageOf())),
            )
                .withTools(portRequest.tools)
                .withStep(thisStep)
                .withTemperature(portRequest.temperature ?: temperature)
            val tokens: (suspend (AgentEvent) -> Unit)? = chunks?.let { send ->
                { event ->
                    if (event is AgentEvent.Token) {
                        emit?.invoke(event)
                        send(ModelChunk(textDelta = event.text))
                    }
                }
            }
            val (response, providerUsage) = callModel(request, context, emit = tokens) { sent ->
                val shown = sent.tools.map { it.name }.toSet()
                offered.merge(thisStep, shown) { current, next -> current intersect next }
            }
            record(providerUsage ?: response.usage ?: Usage())
            if (!response.refusal.isNullOrBlank()) {
                chunks?.invoke(finalChunk(response))
                return response
            }
            val answered = messages + response.message
            var state = AgentState(answered, thisStep, usageOf())
            val turn = LoopTurn()
            for (mw in middleware.asReversed()) {
                try {
                    state = AgentState(mw.afterModel(turn, state, context).messages, thisStep, usageOf())
                } catch (_: Reasked) {
                }
                if (turn.feedback != null || turn.misuse != null) break
            }
            turn.closed = true
            turn.misuse?.let { throw KaitConfigurationException("KAIT-E122", it) }
            val lastAssistant = state.messages.filterIsInstance<Message.Assistant>().lastOrNull()
            val effective = if (lastAssistant == null || messages.any { it === lastAssistant }) {
                Message.Assistant("")
            } else {
                lastAssistant
            }
            val feedback = turn.feedback
            if ((response.message.text.isNotBlank() || response.message.toolCalls.isNotEmpty()) &&
                effective.text.isBlank() && effective.toolCalls.isEmpty() && feedback == null
            ) {
                throw blankedAnswer()
            }
            if (feedback != null) {
                if (chunks != null && !streamOnlyAcceptedText) throw reaskOnStream()
                if (reasksUsed >= maxReasks) {
                    throw AnswerRejectedException(
                        feedback, reasksUsed + 1, messages.filter { m -> discarded.none { it === m } },
                    )
                }
                reasksUsed++
                val rejected = listOf(effective) + notExecuted(effective.toolCalls) + Message.User(feedback)
                discarded += rejected
                messages = messages + rejected
                continue
            }
            val last = state.messages.lastOrNull()
            if (last is Message.User && answered.none { it === last }) throw unansweredUserMessage()
            val accepted = response.withMessage(effective)
            if (accepted.finishReason == FinishReason.Length && effective.toolCalls.isNotEmpty()) {
                cutOff.merge(thisStep, effective.toolCalls.map { it.id }.toSet()) { current, next -> current + next }
            }
            if (chunks != null) {
                if (streamOnlyAcceptedText && effective.text.isNotEmpty()) {
                    emit?.invoke(AgentEvent.Token(effective.text))
                    chunks(ModelChunk(textDelta = effective.text))
                }
                chunks(finalChunk(accepted))
            }
            return accepted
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
        holdsDeadline: Boolean = true,
        turn: TurnSession? = null,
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
        val runTimeout = timeout?.let(::RunTimeout)
        val body: suspend () -> AgentResult = {
            if (conversationId != null && checkpointer != null) {
                threadLocks.withLock(conversationId) {
                    runLoop(message, conversationId, context, structured, emit, modelCalls, runTimeout, turn)
                }
            } else {
                runLoop(message, conversationId, context, structured, emit, modelCalls, runTimeout, turn)
            }
        }
        val run = LoopRun(runIdOverride ?: java.util.UUID.randomUUID().toString(), modelCalls)
        val scoped: suspend () -> AgentResult = {
            try {
                withContext(run) { body() }
            } finally {
                modelCalls.close()
            }
        }
        val bounded: suspend () -> AgentResult = { runTimeout?.bound(scoped) ?: scoped() }
        val deadline = currentCoroutineContext()[RunDeadline]
        if (deadline == null || !holdsDeadline) return bounded()
        return deadline.nestedRun(bounded)
    }

    private suspend fun runLoop(
        message: String,
        conversationId: String?,
        context: C,
        structured: StructuredSpec?,
        emit: (suspend (AgentEvent) -> Unit)?,
        modelCalls: RunModelCalls,
        runTimeout: RunTimeout?,
        session: TurnSession? = null,
    ): AgentResult {
        val messages = ArrayList<Message>()
        val tokens = (currentCoroutineContext()[KaitRun] as? LoopRun)?.tokens ?: AtomicReference(TokenTotals())
        fun usage(): Usage = tokens.get().usage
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
            val drained = modelCalls.drain()
            tokens.updateAndGet { it + drained }
        }

        fun snapshot(): AgentState {
            countModelCalls()
            return AgentState(java.util.Collections.unmodifiableList(messages.toList()), step, usage())
        }

        fun adopt(state: AgentState, previous: AgentState) {
            countModelCalls()
            if (state.messages !== previous.messages) {
                messages.clear()
                messages.addAll(state.messages)
            }
            tokens.updateAndGet { it.atLeast(state.usage) }
        }

        var failure: Throwable? = null
        var result: AgentResult? = null
        var loadedVersion: Long? = null
        var versionedStore: ConversationStore? = null
        var paused = false
        val resumed = session?.restored as? TurnCheckpoint.Tools
        val loopRun = currentCoroutineContext()[KaitRun] as? LoopRun

        /** The turn's checkpoint at a step whose [calls] are known, with the [results] the calls already have. */
        fun toolsCheckpoint(
            calls: List<ToolCall>,
            visible: Set<String>?,
            results: Map<Int, ToolResult>,
            bindings: Map<Int, ApprovalBinding>,
        ): TurnCheckpoint {
            countModelCalls()
            val totals = tokens.get()
            val run = loopRun
            return TurnCheckpoint.Tools(
                conversationId, conversationId?.let { historyMode(checkpointer) }, loadedVersion, messages.toList(),
                discarded.map { gone -> messages.indexOfFirst { it === gone } }.filter { it >= 0 },
                historySize, step, reasksUsed, totals.input, totals.output, completedToolCalls.toList(), calls, visible,
                results, calls.map { declarationOf(toolsByName[it.name]) }, bindings,
                providerAttempts = run?.providerAttemptCount() ?: 0,
                limitCounts = limitCounters(middleware).mapValues { (_, name) -> run?.counter(name)?.get() ?: 0 },
            )
        }

        fun appendToolResults(toolCalls: List<ToolCall>, toolResults: List<ToolResult>) {
            completedToolCalls += toolCalls.zip(toolResults)
                .filter { (_, result) -> result.outcome != ToolCallOutcome.Rejected }
                .map { (call, _) -> call.name }
            for ((call, toolResult) in toolCalls.zip(toolResults)) {
                messages.add(
                    Message.ToolOutput(
                        toolCallId = toolResult.toolCallId,
                        text = toolResult.text,
                        isError = toolResult.isError,
                        toolName = call.name,
                    ),
                )
            }
        }

        try {
            val history = if (resumed != null) {
                emptyList()
            } else if (conversationId != null && checkpointer != null) {
                when (val versioning = checkpointer.versioning) {
                    is CheckpointVersioning.CompareAndSet -> versioning.store.load(conversationId)
                        .also { loadedVersion = it.version; versionedStore = versioning.store }.messages
                    CheckpointVersioning.LastWriterWins -> checkpointer.load(conversationId)
                }
            } else {
                emptyList()
            }
            if (resumed != null) {
                messages.addAll(resumed.messages)
                historySize = resumed.historySize
                step = resumed.step
                reasksUsed = resumed.reasksUsed
                completedToolCalls += resumed.completedToolCalls
                tokens.set(TokenTotals(resumed.inputTokens, resumed.outputTokens))
                // Limits count the whole turn: the counts before the pause go on, whichever process resumes it.
                loopRun?.providerAttempts?.set(resumed.providerAttempts)
                for ((key, name) in limitCounters(middleware)) loopRun?.counter(name)?.set(resumed.limitCounts[key] ?: 0)
                discarded += resumed.discarded.mapNotNull { messages.getOrNull(it) }
                loadedVersion = resumed.conversationVersion
                versionedStore = (checkpointer?.versioning as? CheckpointVersioning.CompareAndSet)?.store
            } else {
                messages.addAll(history)
                historySize = history.size
                messages.add(Message.User(message))
            }
            // A turn's beforeAgent runs once, when it starts; a resumed paused step continues the same turn.
            if (resumed == null) {
                for (mw in middleware) {
                    val before = snapshot()
                    adopt(mw.beforeAgent(before, context), before)
                }
            }
            if (resumed != null) {
                val toolResults = turnTools(
                    session!!, resumed.calls, context, emit, resumed.visibleTools, step, resumed.results, resumed.bindings,
                ) { results, bindings -> toolsCheckpoint(resumed.calls, resumed.visibleTools, results, bindings) }
                if (toolResults == null) {
                    paused = true
                } else {
                    appendToolResults(resumed.calls, toolResults)
                    step++
                }
            }

            while (!paused) {
                if (step >= maxSteps) {
                    countModelCalls()
                    throw MaxStepsExceededException(
                        maxSteps, usage(), visibleMessages(), completedToolCalls.toList(),
                    )
                }
                for (mw in middleware) {
                    countModelCalls()
                    val before = AgentState(
                        java.util.Collections.unmodifiableList(visibleMessages()),
                        step,
                        usage(),
                    )
                    val newerThan = discarded.map { it to visibleAfter(messages, discarded, it) }
                    adopt(mw.beforeModel(before, context), before)
                    for ((discardedMessage, newer) in newerThan) {
                        if (messages.none { it === discardedMessage }) {
                            messages.add(positionBefore(messages, discarded, newer), discardedMessage)
                        }
                    }
                }

                val inRepair = repairStartMessage != null
                val request = ModelRequest(
                    model = model,
                    messages = requestMessages(
                        messages, structured?.schema, context, snapshot(),
                    ),
                )
                    .withTools(if (inRepair) emptyList() else toolSpecs)
                    .withStep(step)
                    .withTemperature(temperature)
                    .withResponseSchema(structured?.schema, structured?.schemaName)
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
                val spent = providerUsage ?: response.usage ?: Usage()
                tokens.updateAndGet { it + spent }
                val preHookMessages = messages.toList()
                val turn = LoopTurn()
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
                    throw blankedAnswer()
                }
                val feedback = turn.feedback
                if (feedback != null) {
                    if (emit != null && !streamOnlyAcceptedText) throw reaskOnStream()
                    if (reasksUsed >= maxReasks) {
                        throw AnswerRejectedException(
                            feedback, reasksUsed + 1,
                            visibleMessages(effectiveMessage),
                        )
                    }
                    reasksUsed++
                    val notExecuted = notExecuted(toolCalls)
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
                    throw unansweredUserMessage()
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
                        maxSteps, usage(), visibleMessages(), completedToolCalls.toList(),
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
                } else if (session != null) {
                    val visible = visibleTools.get()
                    session.save(toolsCheckpoint(toolCalls, visible, emptyMap(), emptyMap()), RunStatus.Running)
                    turnTools(session, toolCalls, context, emit, visible, step, emptyMap(), emptyMap()) { results, bindings ->
                        toolsCheckpoint(toolCalls, visible, results, bindings)
                    }
                } else {
                    // Nothing of a step runs when one of its calls needs a person and this run cannot pause for one.
                    toolCalls.firstOrNull { toolsByName[it.name]?.approval != null }?.let {
                        throw approvalNeededError(it.name, "invoke and stream")
                    }
                    executeTools(toolCalls, context, emit, visibleTools.get(), step)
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
            }
        } catch (e: Throwable) {
            failure = e
        }

        countModelCalls()
        val run = currentCoroutineContext()[KaitRun]
        // A paused turn has not ended: no history is saved and no afterAgent runs until it completes or fails.
        if (paused && failure == null) {
            return result!!
                .withMessages(messages.toList())
                .withUsage(usage())
                .withRunId(run?.runId ?: "")
                .withProviderAttempts(run?.providerAttemptCount() ?: 0)
        }
        val deadlineExpiredAfter = currentCoroutineContext()[RunDeadline]?.expiredAfter
        val timedOut = failure is TimeoutCancellationException &&
            (runTimeout?.expired() == true || deadlineExpiredAfter != null) && !currentCoroutineContext().isActive
        var commitFailure: Throwable? = null
        var committedResult: AgentResult? = null
        if (failure == null) {
            committedResult = result!!
                .withMessages(messages.toList())
                .withUsage(usage())
                .withRunId(run?.runId ?: "")
                .withProviderAttempts(run?.providerAttemptCount() ?: 0)
            if (conversationId != null && checkpointer != null) {
                try {
                    val store = versionedStore
                    if (store != null) {
                        val expected = loadedVersion ?: throw changedSetup(
                            run?.runId ?: "",
                            "its conversation '$conversationId' has no loaded version for its compare-and-set checkpointer",
                        )
                        store.save(conversationId, committedResult.messages, expected)
                    } else {
                        checkpointer.save(conversationId, committedResult.messages)
                    }
                } catch (e: CancellationException) {
                    commitFailure = e
                } catch (e: ConversationVersionConflictException) {
                    commitFailure = e
                } catch (e: KaitConfigurationException) {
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
        val end: RunEnd = when {
            commitFailure != null -> RunEnd.Failed(commitFailure)
            failure == null -> RunEnd.Completed(committedResult!!)
            timedOut -> RunEnd.Failed(KaitTimeoutException(deadlineExpiredAfter ?: timeout!!))
            failure is CancellationException -> RunEnd.Cancelled
            else -> RunEnd.Failed(failure)
        }
        var afterFailure = afterAgentHooks(end, context, ::snapshot, ::adopt)
        // A turn that completed or failed for good is finished after its afterAgent hooks, as `Completed` is sent
        // after them, and its history and arguments leave the run's state; one that can still be resumed or
        // reconciled keeps them.
        val ended = failure ?: commitFailure ?: afterFailure
        if (session != null && (ended == null || endsTurn(ended))) {
            try {
                session.finish()
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (ended != null) ended.addSuppressed(e) else afterFailure = e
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
        val finalResult = completedResult
            .withText(finalText)
            .withMessages(messages.toList())
            .withUsage(usage())
            .withRunId(run?.runId ?: "")
            .withProviderAttempts(run?.providerAttemptCount() ?: 0)
        return finalResult
    }

    /**
     * True when a turn that failed with [error] is over for good. Not for a cancellation or timeout, a refused store
     * change (KAIT-E126, such as a step another process runs or one whose outcome is unknown), a write whose outcome is
     * unknown (KAIT-E123) or a conversation that moved on (KAIT-E124): the run keeps its state for a resume, a
     * reconciler or the application.
     */
    private fun endsTurn(error: Throwable): Boolean =
        error !is CancellationException && error !is KaitTimeoutException && error !is ExecutionConflictException &&
            error !is UnknownToolOutcomeException && error !is ConversationVersionConflictException &&
            !isTransientProviderFailure(error)

    /** A provider failure that can pass, a rate limit or one with no status or a 5xx: the turn keeps its state for a resume. */
    private fun isTransientProviderFailure(error: Throwable): Boolean =
        error is RateLimitException || (error is ProviderException && error.statusCode.let { it == null || it >= 500 })

    /**
     * Runs every afterAgent hook in reverse registration order, under NonCancellable and bounded by cleanupTimeout, as
     * a run ends. A hook sees [end], or the failure of a hook that ran before it; [adopt] gets a replacement only when
     * that is [RunEnd.Completed]. Returns the hooks' failure, the later ones suppressed into the first.
     */
    private suspend fun afterAgentHooks(
        end: RunEnd,
        context: C,
        snapshot: () -> AgentState,
        adopt: (AgentState, AgentState) -> Unit,
    ): Throwable? {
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
        return afterFailure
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
        val lastProvider = java.util.concurrent.atomic.AtomicReference<ModelResponse?>(null)
        var handler: suspend (ModelRequest) -> ModelResponse = { req ->
            onSent(req)
            RunBudget.check()
            val run = currentCoroutineContext()[KaitRun] as? LoopRun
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
            RunBudget.charge(budgetedUsage(response.usage, req.messages, response.message, TokenEstimator.Approximate))
            lastProvider.set(response)
            response
        }
        for (mw in chain.asReversed()) {
            val next = handler
            handler = { req ->
                onSent(req)
                mw.wrapModelCall(req, context, next)
            }
        }
        val returned = if (emit == null) {
            handler(request)
        } else {
            withContext(StreamEmission()) { handler(request) }
        }
        val response = keepProviderSignals(returned, lastProvider.get())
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

    /**
     * A `wrapModelCall` middleware may rewrite the message, but not hide what the last provider response it got
     * signalled: a [FinishReason.Length] truncation, so a cut-off tool call never runs, or a refusal. A middleware
     * that asks again keeps the newer response's signals; one that never called the provider keeps its own.
     */
    private fun keepProviderSignals(returned: ModelResponse, provider: ModelResponse?): ModelResponse {
        if (provider == null) return returned
        var kept = returned
        if (provider.finishReason == FinishReason.Length && kept.finishReason != FinishReason.Length) {
            kept = kept.withFinishReason(FinishReason.Length)
        }
        if (!provider.refusal.isNullOrBlank() && kept.refusal.isNullOrBlank()) kept = kept.withRefusal(provider.refusal)
        return kept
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
                    chunk.finishReason?.let { finishReason = it }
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
        )
            .withRefusal(refusal.toString().takeIf { it.isNotEmpty() })
    }

    @ExperimentalKaitApi
    override suspend fun start(message: String, context: C, runId: String, conversationId: String?, owner: TurnOwner?): Turn {
        val turn = startTurn(message, conversationId, runId, owner, "start")
        return turnOf(turn, run(message, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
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
        return turnOf(turn, run(message, conversationId, context, structured = null, emit = null, runIdOverride = runId, turn = turn))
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
        val durable = DurableRunState(store, runId)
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
        val durable = DurableRunState(store, runId)
        durable.version = store.saveRun(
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

    /**
     * Runs the tool calls of one model step of a turn, after [known] ones, which already have a result. When a call
     * needs a person, the step is settled first: its reads and unknown calls run in call order, and every call that needs
     * a person is checked against the approvals of the run, each binding compared with the one [settled] at the pause
     * (a difference refuses the step before any write); an approval is requested for each one without. While one is
     * pending no write runs and the turn pauses: [checkpoint] with the results and bindings so far is saved, the pending
     * approvals are put on [turn], and the return is null. Then the writes run in call order, and nothing pauses again:
     * an approved write runs under its approval, a rejected or expired one gets its result, one whose binding changed
     * since, as after an earlier write of the step, is refused, and every other write runs recorded, so a resumed turn
     * reads its result back.
     */
    private suspend fun turnTools(
        turn: TurnSession,
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visible: Set<String>?,
        step: Int,
        known: Map<Int, ToolResult>,
        settled: Map<Int, ApprovalBinding>,
        checkpoint: (Map<Int, ToolResult>, Map<Int, ApprovalBinding>) -> TurnCheckpoint,
    ): List<ToolResult>? {
        val results = known.mapValues { (index, result) -> result.withToolCallId(calls[index].id) }.toMutableMap()
        val bindings = settled.toMutableMap()
        val unannounced = mutableSetOf<Int>()
        fun runsPlain(call: ToolCall): Boolean {
            val tool = toolsByName[call.name]
            return tool == null || call.argumentsError != null || !tool.writes
        }
        if (calls.any { runsPlain(it).not() && toolsByName[it.name]?.approval != null }) {
            val pending = mutableListOf<PendingApproval>()
            for ((index, call) in calls.withIndex()) {
                if (index in results) continue
                val tool = toolsByName[call.name]?.takeUnless { runsPlain(call) }
                when {
                    tool == null -> results[index] = executeTool(call, context, emit, visible, operationIdFor(turn.durable.runId, step, index))
                    tool.approval != null -> when (
                        val probed = approvalCall(turn, tool, call, context, visible, step, index, null, bindings[index], settling = true)
                    ) {
                        is LoopApproval.Waiting -> {
                            bindings[index] = probed.approval.binding
                            pending += pendingApproval(
                                probed.approval.approvalId, call.id, call.name, call.arguments, probed.approval.binding,
                                probed.approval.expiresAt,
                            ).withReference(turn.durable.store.approvalReference(turn.durable.runId, probed.approval.approvalId))
                        }
                        is LoopApproval.Ready -> bindings[index] = probed.binding
                        is LoopApproval.Done -> {
                            results[index] = probed.result.withToolCallId(call.id)
                            unannounced += index
                        }
                    }
                    else -> Unit
                }
            }
            if (pending.isNotEmpty()) {
                turn.save(checkpoint(results, bindings), RunStatus.Waiting)
                turn.paused = pending
                return null
            }
        }
        val ordered = ArrayList<ToolResult>(calls.size)
        for ((index, call) in calls.withIndex()) {
            val earlier = results[index]
            if (earlier != null) {
                if (index in unannounced) announce(call, earlier, emit)
                ordered += earlier
                continue
            }
            val runId = turn.durable.runId
            val tool = toolsByName[call.name]
            ordered += when {
                runsPlain(call) -> executeTool(call, context, emit, visible, operationIdFor(runId, step, index))
                tool!!.approval != null -> when (
                    val done = approvalCall(turn, tool, call, context, visible, step, index, emit, bindings[index], settling = false)
                ) {
                    is LoopApproval.Done -> done.result.withToolCallId(call.id)
                    is LoopApproval.Waiting, is LoopApproval.Ready ->
                        throw IllegalStateException("Once a step's writes run, an approval call neither waits nor stays ready.")
                }
                else -> {
                    val calls = ApprovalCalls(approvalLease(timeout)) { _, _ ->
                        throw IllegalStateException("A recorded write runs without the approval gate.")
                    }
                    val recorded = calls.recordedWrite(turn.durable, call, StepKey(turnStepId(step, index), 0), null) { atHandler ->
                        executeTool(call, context, emit, visible, operationIdFor(runId, step, index), onHandler = atHandler)
                    }
                    recorded.withToolCallId(call.id)
                }
            }
        }
        return ordered
    }

    /** Sends the start and end of a call whose result was settled without running it in this pass, when streamed. */
    private suspend fun announce(call: ToolCall, result: ToolResult, emit: (suspend (AgentEvent) -> Unit)?) {
        if (emit == null) return
        emit(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit(AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome))
    }

    /**
     * The binding an approval of [call], call [index] of model step [step] of run [runId], needs now: the run, the
     * call's step, the tool, its arguments and what the tool derives from them. Null when the tool's own check refuses
     * the call, so that no approval is asked for it.
     */
    private suspend fun bindingOf(runId: String, tool: Tool, call: ToolCall, context: C, step: Int, index: Int): ApprovalBinding? {
        val admission = tool.admit(call.arguments, context) as? ToolAdmission.NeedsApproval ?: return null
        return ApprovalBinding(
            runId, StepKey(turnStepId(step, index), 0), tool.name, canonicalArgumentsHash(call.arguments),
            admission.principal, admission.tenant, admission.domainVersion,
        )
    }

    /**
     * One call of a turn to a tool that needs a person, through the approval runtime. While [settling] the step, it
     * runs nothing: an approval that permits the call leaves it ready, and a binding that differs from the [settled]
     * one refuses the step. Once the step's writes run, it never asks for an approval: a call without one that permits
     * it now, its binding changed since it was settled included, gets a refusal as its result.
     */
    private suspend fun approvalCall(
        turn: TurnSession,
        tool: Tool,
        call: ToolCall,
        context: C,
        visible: Set<String>?,
        step: Int,
        index: Int,
        emit: (suspend (AgentEvent) -> Unit)?,
        settled: ApprovalBinding?,
        settling: Boolean,
    ): LoopApproval {
        val runId = turn.durable.runId
        val operationId = operationIdFor(runId, step, index)
        val declared = tool.approval ?: throw IllegalStateException("Only a tool that needs a person makes an approval call.")
        // Refused by the tool's own check: the gate answers it, and no approval is asked for.
        val requested = bindingOf(runId, tool, call, context, step, index)
            ?: return LoopApproval.Done(executeTool(call, context, emit, visible, operationId))
        // An approver who changed the arguments approved that call instead: it runs, and is gated, with them.
        val edit = turn.durable.store.loadRun(runId)?.approvals
            ?.lastOrNull { it.binding.step == requested.step }
            ?.takeIf { it.binding == requested && it.state == ApprovalState.Approved && it.editedArguments != null && declared.editable }
        val runs = edit?.editedArguments?.let(call::withArguments) ?: call
        val binding = if (edit == null) {
            requested
        } else {
            bindingOf(runId, tool, runs, context, step, index)
                ?: return LoopApproval.Done(executeTool(runs, context, emit, visible, operationId, edit = edit))
        }
        val calls = ApprovalCalls(declared.lease ?: approvalLease(timeout)) { gatedCall, beforeRun ->
            executeTool(gatedCall, context, emit, visible, operationId, beforeRun = beforeRun, edit = edit)
        }
        return try {
            calls.inLoop(
                turn.durable, runs, requested.step, binding, requested, declared.editable, settled,
                { turn.durable.store.now().plusMillis(declared.expiresIn.inWholeMilliseconds) },
                { approval, by -> declared.accepts(approval, by) },
                declared.lease, settling, turn.rejections,
            )
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.ApprovalExpired) throw e
            LoopApproval.Done(
                ToolResult(call.id, approvalExpiredText(e.approvalId), isError = true).withOutcome(ToolCallOutcome.Rejected),
            )
        }
    }

    private suspend fun executeTools(
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visibleTools: Set<String>? = null,
        step: Int = 0,
    ): List<ToolResult> {
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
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
        throwErrors: Boolean = throwOnToolError,
        beforeRun: (suspend (ToolCallRequest) -> ApprovalStep)? = null,
        edit: ApprovalRecord? = null,
        recordInterrupted: Boolean = false,
        refuseUndeclaredWrite: Boolean = false,
        fromTruncatedReply: Boolean = false,
        onHandler: (suspend (ToolCallRequest) -> LeaseDeadline)? = null,
    ): ToolResult {
        if (call.argumentsError != null) {
            return toolError(
                call,
                "Arguments for tool '${call.name}' were not valid JSON " +
                    "(${call.argumentsError}), so the tool was not executed. " +
                    "Call the tool again with arguments matching its schema.",
                emit,
                throwErrors,
            )
        }
        val tool = toolsByName[call.name]
            ?: return toolError(call, "Unknown tool '${call.name}'.", emit, throwErrors)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        val operation = ToolOperation()
        val refusal = when {
            fromTruncatedReply ->
                "the model reply that made this call was truncated (finishReason=LENGTH), so its arguments may be " +
                    "incomplete; ask the model again"
            visibleTools != null && call.name !in visibleTools ->
                "tool '${call.name}' was not offered in the model request at this step"
            else -> null
        }
        if (refusal != null) {
            val denial = ToolDeniedException(call.name, refusal)
            for (mw in middleware) {
                mw.onToolRejected(ToolCallRequest(call, tool).withOperationId(operationId), denial, context)
            }
            val rejected = finishTool(
                call, emit,
                ToolResult(call.id, GateDenial(denial).text, isError = true)
                    .withOutcome(operation.end(OperationEvent.Refused)),
            )
            if (throwErrors) throw denial
            return rejected
        }

        var approved: GateApproval? = null
        var atHandler: (suspend () -> LeaseDeadline)? = null
        var held: HeldApproval? = null
        var notice: String? = null
        val handlerClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val handlerEntered = java.util.concurrent.atomic.AtomicBoolean(false)
        val executed = java.util.concurrent.atomic.AtomicReference<ToolCallOutcome?>(null)
        var handler: suspend (ToolCallRequest) -> ToolResult = { req ->
            if (handlerClosed.get()) {
                throw KaitConfigurationException(
                    "KAIT-E120",
                    "wrapToolCall handler for tool '${call.name}' was called " +
                        "after the tool call finished, so the tool was not " +
                        "executed. Call handler during wrapToolCall, not later.",
                )
            }
            fun beforeGate() = KaitConfigurationException(
                "KAIT-E120",
                "wrapToolCall handler for tool '${call.name}' was called " +
                    "before the policy gate approved it, so the tool was not " +
                    "executed. Call handler during wrapToolCall, not later.",
            )
            fun moreThanOnce() = KaitConfigurationException(
                "KAIT-E120",
                "wrapToolCall called its handler more than once for tool " +
                    "'${call.name}', so the tool was not executed again. " +
                    "Call handler once; declare retries with the tool retry policy.",
            )
            val state = operation.state
            if (state == OperationState.Proposed || state == OperationState.AwaitingApproval) throw beforeGate()
            if (state != OperationState.Authorized || !handlerEntered.compareAndSet(false, true)) throw moreThanOnce()
            val approval = approved ?: throw beforeGate()
            val gate = approval.request
            if (req != gate) {
                throw KaitConfigurationException(
                    "KAIT-E119",
                    "Tool '${call.name}' was changed after the policy gate " +
                        "approved it, so it was not executed. Rewrite tool " +
                        "arguments in afterModel, before the gate runs.",
                )
            }
            // A tool that needs a person's approval is admitted only with the approval in hand, checked at the store's
            // time once; the retries of that one start are admitted at the same instant, so expiry never cuts them off.
            val heldAt = held?.let { given -> given.now().let { at -> HeldApproval(given.approval) { at } } }
            val admitted = when (val given = admitWith(approval.admission, heldAt, call.name)) {
                is ToolAdmission.Admitted -> given
                is ToolAdmission.Denied -> throw given.error
                is ToolAdmission.NeedsApproval -> throw approvalNeededError(call.name, "this call")
            }
            // An approval call records that it is executing here, after every middleware, so a middleware answer or a
            // throw before this point leaves the approval unused and no step started.
            val lease = atHandler?.invoke() ?: onHandler?.invoke(gate)
            if (!operation.startHandler()) throw moreThanOnce()
            if (tool.writes) currentCoroutineContext()[WriteCallRecorder]?.record(call.name, gate.idempotencyKey)
            var retriesLogged = false
            val produced = try {
                ToolResult(
                    call.id,
                    withinLease(lease, gate) {
                        executeWithRetry(
                            gate, admitted,
                            readmit = { admitWith(tool.admit(admitted.arguments, context), heldAt, call.name) },
                            restrict = { restrictionDenial(gate, context) },
                            exhausted = { retriesLogged = true },
                        )
                    },
                )
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                if (tool.writes) {
                    val unknown = UnknownToolOutcomeException(
                        call.name, gate.idempotencyKey, cause = e,
                    )
                    if (throwErrors) throw unknown
                    reportToolFailure(gate.runId, call.name, unknown, retriesLogged)
                    ToolResult(call.id, "Error: ${unknown.message}", isError = true)
                        .withOutcome(ToolCallOutcome.Unknown)
                } else if (e is TimeoutCancellationException) {
                    if (throwErrors) {
                        throw ToolException(
                            call.name,
                            "Tool '${call.name}' timed out inside the tool or a wrapToolCall middleware, " +
                                "not at the run timeout or toolTimeoutMiddleware: ${e.message}",
                            e,
                        )
                    }
                    reportToolFailure(gate.runId, call.name, e, retriesLogged)
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' timed out (${e.message}). Retry with a narrower request.",
                        isError = true,
                    )
                } else {
                    if (throwErrors) {
                        throw ToolException(
                            call.name,
                            "Tool '${call.name}' was cancelled while its run was still active: ${e.message}",
                            e,
                        )
                    }
                    reportToolFailure(gate.runId, call.name, e, retriesLogged)
                    ToolResult(
                        call.id,
                        "Error: Tool '${call.name}' was cancelled while its run was still active (${e.message}).",
                        isError = true,
                    )
                }
            } catch (e: UnknownToolOutcomeException) {
                if (throwErrors) throw e
                reportToolFailure(gate.runId, call.name, e, retriesLogged)
                ToolResult(call.id, "Error: ${e.message}", isError = true)
                    .withOutcome(ToolCallOutcome.Unknown)
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: ToolDeniedException) {
                if (throwErrors) throw e
                ToolResult(call.id, "Error: tool call denied: ${e.reason}", isError = true)
                    .withOutcome(ToolCallOutcome.Rejected)
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                if (throwErrors) {
                    throw if (e is ToolException) e
                    else ToolException(call.name, "Tool '${call.name}' failed: ${e.message}", e)
                }
                reportToolFailure(gate.runId, call.name, e, retriesLogged)
                ToolResult(call.id, toolErrorText(call.name, e), isError = true)
            }
            executed.set(produced.outcome)
            produced
        }
        val innermost = handler
        handler = { req ->
            try {
                innermost(req)
            } catch (e: Throwable) {
                if (operation.state == OperationState.Executing && executed.get() == null) {
                    executed.set(handlerThrewOutcome(e, tool.writes))
                }
                throw e
            }
        }
        for (mw in middleware.asReversed()) {
            val next = handler
            handler = { req -> settleToolResult(mw.wrapToolCall(req, context, next), executed.get(), tool.writes) }
        }
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
        val request = ToolCallRequest(call, tool).withRunId(runId).withOperationId(operationId)
        val result = try {
            val approval = when (val gate = enforcePolicyGate(request, tool, context)) {
                is GateDenial -> {
                    for (mw in middleware) mw.onToolRejected(request, gate.exception, context)
                    val denied = operation.end(OperationEvent.GateDenied)
                    if (throwErrors) throw gate.exception
                    val text = edit?.let { editRefusedNotice(it) + gate.text } ?: gate.text
                    return finishTool(call, emit, ToolResult(call.id, text, isError = true).withOutcome(denied))
                }
                is GateApproval -> gate
            }
            if (approval.admission is ToolAdmission.NeedsApproval && beforeRun == null) {
                throw approvalNeededError(call.name, "a call that cannot pause, such as a run scope's tool port,")
            }
            operation.on(if (beforeRun == null) OperationEvent.GateAllowed else OperationEvent.ApprovalNeeded)
            if (refuseUndeclaredWrite && tool.writes && approval.request.declaredIdempotencyKey == null) {
                throw undeclaredWriteKey(call.name, operationId)
            }
            if (beforeRun != null) {
                val decided = beforeRun(approval.request)
                decided.event?.let(operation::on)
                decided.result?.let { return finishTool(call, emit, it) }
                atHandler = decided.atHandler
                held = decided.held
                notice = decided.notice
            }
            approved = approval
            val returned = try {
                settleToolResult(handler(approval.request), executed.get(), tool.writes).withToolCallId(call.id)
                    .let { result -> notice?.takeIf { handlerEntered.get() }?.let { result.withText(it + result.text) } ?: result }
            } finally {
                handlerClosed.set(true)
            }
            operation.settle(returned.outcome)
            returned
        } catch (e: Throwable) {
            val state = operation.state
            val handlerCalled = state == OperationState.Executing
            var outcome = thrownOutcome(e, tool.writes, executed.get(), handlerCalled)
            if (!state.terminal) {
                try {
                    operation.on(thrownEvent(state, e, outcome))
                } catch (illegal: IllegalStateException) {
                    e.addSuppressed(illegal)
                }
            }
            // An approval that expired before the call ran ends it Rejected, with the text its turn records.
            val expired = operation.state == OperationState.Expired && e is ExecutionConflictException
            if (expired) outcome = outcomeOf(operation.state) ?: outcome
            withContext(NonCancellable) {
                emit?.invoke(
                    AgentEvent.ToolFinished(
                        call.id, call.name,
                        if (expired) approvalExpiredText((e as ExecutionConflictException).approvalId) else "Error: ${e.message ?: e::class.simpleName}",
                        isError = true, outcome = outcome,
                    ),
                )
            }
            val started = approved
            if (tool.writes && outcome == ToolCallOutcome.Unknown && handlerCalled) {
                currentCoroutineContext()[DurableStepElement]?.noteUnknownWrite(
                    call.name, started?.request?.idempotencyKey ?: request.idempotencyKey,
                )
            }
            if (recordInterrupted && e is CancellationException && tool.writes && started != null) {
                val unknown = UnknownToolOutcomeException(call.name, started.request.idempotencyKey, cause = e)
                currentCoroutineContext()[InterruptedWriteRecorder]?.record(
                    call,
                    ToolResult(call.id, "Error: ${unknown.message}", isError = true)
                        .withOutcome(ToolCallOutcome.Unknown),
                    e,
                )
            }
            throw e
        }
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, result.text, result.isError, result.outcome,
            ),
        )
        if (tool.writes && result.outcome == ToolCallOutcome.Unknown) {
            currentCoroutineContext()[DurableStepElement]?.noteUnknownWrite(
                call.name, approved?.request?.idempotencyKey ?: request.idempotencyKey,
            )
        }
        return result
    }

    /**
     * Applied to what every `wrapToolCall` layer returns, so an outer middleware, such as a listener, sees it too.
     * The runtime owns the outcome of a call that ran: [returned] keeps the text `wrapToolCall` middleware gave it,
     * but an [executed] `Unknown` stays `Unknown`, and a write keeps the outcome it [executed] with, its error flag
     * following it. A read's flag and outcome are middleware's to change; a call that never ran keeps [returned].
     */
    private fun settleToolResult(returned: ToolResult, executed: ToolCallOutcome?, writes: Boolean): ToolResult = when {
        executed == null -> returned
        executed == ToolCallOutcome.Unknown -> returned.withIsError(true).withOutcome(ToolCallOutcome.Unknown)
        writes -> returned.withIsError(executed != ToolCallOutcome.Completed).withOutcome(executed)
        else -> returned
    }

    /**
     * Runs [admitted], retrying under [ToolRetryPolicy.Transient] with a linear backoff of `initialBackoff * attempt`
     * and no jitter. Every attempt reuses the gate's idempotency key. A write retries only when its tool declares a
     * key; without one it runs once. Denials, configuration errors, argument errors, an [UnknownToolOutcomeException]
     * the handler throws itself, cancellation and fatal JVM errors are never retried. A write that ends in anything
     * other than a [ToolException] is [UnknownToolOutcomeException] (KAIT-E123): it started, so it may have taken
     * effect. An admission runs once, so each retry is admitted again by [readmit], the tool's allow check, and then
     * checked by [restrict], the agent's tool restrictions: a retry either denies is not run, and ends the call with
     * that denial, or Unknown for a write whose earlier attempt may have landed.
     */
    private suspend fun executeWithRetry(
        request: ToolCallRequest,
        admitted: ToolAdmission.Admitted,
        readmit: suspend () -> ToolAdmission,
        restrict: suspend () -> ToolDeniedException?,
        exhausted: () -> Unit,
    ): String {
        val policy = (request.tool.retry as? ToolRetryPolicy.Transient)
            ?.takeIf { !request.tool.writes || request.declaredIdempotencyKey != null }
        var attempt = 0
        var mayHaveLanded = false
        var current = admitted
        while (true) {
            attempt++
            try {
                return current.execute(request.idempotencyKey)
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownToolOutcomeException) {
                throw e
            } catch (e: ToolDeniedException) {
                throw e
            } catch (e: KaitConfigurationException) {
                throw e
            } catch (e: Throwable) {
                if (isFatal(e)) throw e
                val argumentError = e is ToolException && e.cause is IllegalArgumentException
                if (policy == null || argumentError || attempt >= policy.maxAttempts) {
                    if (policy != null && !argumentError) {
                        logToolRetriesExhausted(request.runId, request.name, e, attempt)
                        exhausted()
                    }
                    // A ToolException says only that its own attempt did nothing; an earlier attempt may have landed.
                    if (!request.tool.writes || (e is ToolException && !mayHaveLanded)) throw e
                    throw UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = e)
                }
                if (e !is ToolException) mayHaveLanded = true
                val wait = policy.initialBackoff * attempt
                logToolRetry(request.runId, request.name, e, attempt, wait)
                delay(wait)
                fun refused(error: KaitException): Nothing {
                    if (request.tool.writes && mayHaveLanded) {
                        throw UnknownToolOutcomeException(request.name, request.idempotencyKey, cause = error)
                    }
                    throw error
                }
                current = when (val again = readmit()) {
                    is ToolAdmission.Admitted -> restrict()?.let { refused(it) } ?: again
                    is ToolAdmission.Denied -> refused(again.error)
                    is ToolAdmission.NeedsApproval -> throw approvalNeededError(request.name, "a retry")
                }
            }
        }
    }

    /**
     * Runs [handler], the handler of a call this process started under [lease], until the lease ends: a handler that
     * suspends is cancelled then, retries included. From the lease end on another process may report the call unknown,
     * so whatever a handler still running then returns or throws, a handler that swallowed its cancellation or blocked
     * without suspending included, the call's outcome is unknown. Without a lease it runs unbounded.
     */
    private suspend fun withinLease(lease: LeaseDeadline?, request: ToolCallRequest, handler: suspend () -> String): String {
        if (lease == null) return handler()
        val caller = currentCoroutineContext()
        val cut = java.util.concurrent.atomic.AtomicBoolean(false)
        fun ended(): Boolean = cut.get() || lease.ends.hasPassedNow()
        val returned = try {
            withTimeoutOrNull(lease.left) {
                try {
                    handler()
                } finally {
                    if (!isActive && caller.isActive) cut.set(true)
                }
            }
        } catch (e: Throwable) {
            if (isFatal(e) || (e is CancellationException && !caller.isActive) || !ended()) throw e
            throw leaseEnded(lease, request, e)
        }
        if (returned == null || ended()) throw leaseEnded(lease, request, null)
        return returned
    }

    private fun leaseEnded(lease: LeaseDeadline, request: ToolCallRequest, cause: Throwable?): UnknownToolOutcomeException =
        UnknownToolOutcomeException(
            request.name,
            request.idempotencyKey,
            "Tool '${request.name}' was still running when its lease ended at ${lease.until}, so its outcome is unknown " +
                "for intent '${request.idempotencyKey}', whatever it returned or threw after that: it may still land if " +
                "the tool kept acting after cancellation. Do not retry under a new identity; query or reconcile intent " +
                "'${request.idempotencyKey}' first. Give a tool that can run longer a longer lease (requireApproval(lease " +
                "= ...) or callAfterApproval(lease = ...)), or a longer run timeout for a write that needs no person.",
            cause,
        )

    /** [admission], or for a tool that needs a person what the approval [held] admits at the store's time; KAIT-E135 without one. */
    private suspend fun admitWith(admission: ToolAdmission, held: HeldApproval?, toolName: String): ToolAdmission = when (admission) {
        is ToolAdmission.NeedsApproval -> {
            val given = held ?: throw approvalNeededError(toolName, "this call")
            val now = given.now()
            val approval = given.approval
            if (!now.isBefore(approval.expiresAt)) {
                throw ExecutionConflictException(
                    approval.binding.runId, ExecutionConflictReason.ApprovalExpired, step = approval.binding.step,
                    approvalId = approval.approvalId,
                )
            }
            admitApproved(admission, approval, now)
        }
        else -> admission
    }

    private suspend fun enforcePolicyGate(
        request: ToolCallRequest,
        tool: Tool,
        context: C,
    ): GateOutcome {
        val admitted = tool.admit(request.arguments, context)
        val declaredKey = when (admitted) {
            is ToolAdmission.Denied -> return GateDenial(admitted.error)
            is ToolAdmission.Admitted -> admitted.declaredIdempotencyKey
            is ToolAdmission.NeedsApproval -> admitted.declaredIdempotencyKey
        }
        val gated = request.withDeclaredIdempotencyKey(declaredKey)
        restrictionDenial(gated, context)?.let { return GateDenial(it) }
        return GateApproval(gated, admitted)
    }

    /** The denial of the first of the agent's tool restrictions that denies [gated], or null when all allow it; one that throws denies. */
    private suspend fun restrictionDenial(gated: ToolCallRequest, context: C): ToolDeniedException? {
        for (restriction in restrictions) {
            val decision = try {
                restriction.restrict(gated, context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = "restriction '${restriction.name}' failed; restrictions fail closed"
                return ToolDeniedException(gated.name, reason, restriction.name, e)
            }
            if (decision is ToolDecision.Deny) return ToolDeniedException(gated.name, decision.reason, restriction.name)
        }
        return null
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
        throwErrors: Boolean = throwOnToolError,
    ): ToolResult {
        val refused = ToolOperation().end(OperationEvent.Refused)
        emit?.invoke(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
        emit?.invoke(
            AgentEvent.ToolFinished(
                call.id, call.name, message, isError = true,
                outcome = refused,
            ),
        )
        if (throwErrors) throw ToolException(call.name, message)
        return ToolResult(call.id, "Error: $message", isError = true)
            .withOutcome(refused)
    }
}

/**
 * One streamed event on its way to the collector. A write's [AgentEvent.ToolStarted] carries [taken], completed once
 * the collector's emit returned, and its handler waits for it: a write the collector never saw start never starts.
 */
private class StreamDelivery(val event: AgentEvent, val taken: CompletableDeferred<Unit>?)

private sealed interface GateOutcome

/** The gate let [request] through; [admission] is the tool's own, Admitted or, for a tool that needs a person, NeedsApproval. */
private class GateApproval(
    val request: ToolCallRequest,
    val admission: ToolAdmission,
) : GateOutcome

/** KAIT-E135: tool [toolName] needs a person's approval and [path] cannot pause for one, so it did not run. */
internal fun approvalNeededError(toolName: String, path: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E135",
        "Tool '$toolName' needs a person's approval (declared with requireApproval), and $path cannot pause for " +
            "one, so it did not run. Run the turn with agent.start(message, context, runId, conversationId, owner), " +
            "which returns Turn.AwaitingApproval when it pauses, and continue it with agent.resume(runId, context, " +
            "owner, decisions), owner = TurnOwner(principal, tenant) from the authenticated session; in a run scope, " +
            "call the tool with callAfterApproval.",
    )

private class GateDenial(
    val exception: KaitException,
    val text: String = if (exception is ToolDeniedException) {
        "Error: tool call denied: ${exception.reason}"
    } else {
        "Error: ${exception.message}"
    },
) : GateOutcome

private class StructuredValidation(
    val error: String,
    val kind: StructuredOutputFailure,
    val field: String? = null,
    val rawReply: String? = null,
)

private class StructuredSpec(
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


@OptIn(ExperimentalKaitApi::class)
/** Runs a scope's block between the agent's beforeAgent and afterAgent hooks; a child scope runs its own. */
internal interface ScopeHooks {
    suspend fun <T> run(block: suspend () -> T): T
}

internal class LoopRunScope<C>(
    override val runId: String,
    override val model: ModelPort,
    override val tools: ToolPort,
    private val usageOf: () -> Usage,
    private val modelCalls: RunModelCalls,
    private val durable: DurableRunState?,
    private val approvalCalls: ApprovalCalls,
    private val hooks: ScopeHooks,
) : KaitRunScope<C>() {
    override val usage: Usage get() = usageOf()

    @ExperimentalKaitApi
    override suspend fun <T> childScope(block: suspend KaitRunScope<C>.() -> T): T {
        val child = LoopRunScope<C>(
            java.util.UUID.randomUUID().toString(), model, tools, usageOf, modelCalls, durable, approvalCalls, hooks,
        )
        val parent = currentCoroutineContext()[KaitRun] as? LoopRun
        return withContext(
            LoopRun(
                child.runId, modelCalls, parent?.providerAttempts ?: AtomicInteger(0),
                parent?.tokens ?: AtomicReference(TokenTotals()),
            ),
        ) { hooks.run { child.block() } }
    }

    @ExperimentalKaitApi
    override suspend fun <T> durableStep(
        id: String,
        version: Int,
        boundTo: JsonElement,
        serializer: KSerializer<T>,
        block: suspend KaitRunScope<C>.() -> T,
    ): T {
        val state = durable ?: throw KaitConfigurationException(
            "KAIT-E210",
            "durableStep '$id' needs an execution store, but this run scope has none, so nothing " +
                "would be recorded. Open the scope with runScope(executionStore, runId, context) " +
                "using a stable run id.",
        )
        val key = StepKey(id, version)
        val bound = boundToHash(boundTo)
        state.mutex.withLock {
            val stored = state.loadOrCreate()
            val record = stored.stepRecord(key)
            if (record != null) {
                val recorded = ((record.intent as? JsonObject)?.get("boundTo") as? JsonPrimitive)
                    ?.takeIf { it.isString }?.content
                if (recorded != bound) throw boundToConflict(state.runId, key, recorded, bound)
            }
            when (record) {
                is StepRecord.Completed -> return recordedResult(state.runId, key, record.result, serializer)
                is StepRecord.Failed -> throw DurableStepFailedException(state.runId, key, recordedMessage(record.error))
                is StepRecord.Started -> throw ExecutionConflictException(
                    state.runId, ExecutionConflictReason.StepOutcomeUnknown,
                    expectedVersion = state.version, actualVersion = stored.run.version, step = key,
                )
                null -> Unit
            }
            state.version = state.store.startStep(state.runId, key, durableStepIntent(id, version, bound), state.version)
        }
        val element = DurableStepElement(state, key, currentCoroutineContext()[DurableStepElement])
        val result = try {
            withContext(element) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (e is KaitException && e.outcome == RunOutcome.UnknownOutcome) throw e
            try {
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
            } catch (storeFailure: Throwable) {
                e.addSuppressed(storeFailure)
            }
            throw e
        }
        element.unknownWrite?.let { (toolName, intentId) -> throw unknownWriteInStep(state.runId, key, toolName, intentId) }
        val encoded = try {
            Json.encodeToJsonElement(serializer, result)
        } catch (e: Exception) {
            throw unencodableResult(state.runId, key, serializer, e)
        }
        state.mutex.withLock {
            state.version = state.store.completeStep(
                state.runId, key,
                buildJsonObject {
                    put("v", 1)
                    put("result", encoded)
                },
                state.version,
            )
        }
        return result
    }

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
    ): ApprovalCall = approvalCalls.call(
        durable, id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers = null, lease = null,
    )

    @ExperimentalKaitApi
    override suspend fun callAfterApproval(
        id: String,
        version: Int,
        toolName: String,
        arguments: JsonObject,
        principal: String,
        tenant: String,
        domainVersion: String,
        expiresAt: java.time.Instant,
        approvers: (suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean)?,
        lease: Duration?,
    ): ApprovalCall = approvalCalls.call(
        durable, id, version, toolName, arguments, principal, tenant, domainVersion, expiresAt, approvers, lease,
    )
}

/**
 * The lease an approval call's start records when the caller gives none: the run timeout, which bounds the tool,
 * plus a margin for the store writes around it; an agent without a run timeout gets [DEFAULT_APPROVAL_LEASE].
 */
internal fun approvalLease(runTimeout: Duration?): Duration = (runTimeout ?: DEFAULT_APPROVAL_LEASE) + APPROVAL_LEASE_MARGIN

internal val DEFAULT_APPROVAL_LEASE: Duration = 10.minutes
internal val APPROVAL_LEASE_MARGIN: Duration = 30.seconds

/**
 * The `boundTo` durableStep records in a step's intent, `{"step":<id>,"version":<version>,"boundTo":<this>}`:
 * [canonicalArgumentsHash] of `{"boundTo":<boundTo>}`.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun boundToHash(boundTo: JsonElement): String = canonicalArgumentsHash(buildJsonObject { put("boundTo", boundTo) })

/** The intent durableStep records when it starts step [id] at [version] bound to the [boundToHash] [bound]. */
internal fun durableStepIntent(id: String, version: Int, bound: String): JsonObject =
    buildJsonObject { put("step", id); put("version", version); put("boundTo", bound) }

private fun unknownWriteInStep(runId: String, step: StepKey, toolName: String, intentId: String): UnknownToolOutcomeException =
    UnknownToolOutcomeException(
        toolName, intentId,
        "Tool '$toolName' outcome is unknown for intent '$intentId', a write in durable step '${step.id}' version " +
            "${step.version} of run '$runId'. The block returned, but the step was not recorded completed: it stays " +
            "started, and calling it again throws KAIT-E126 until it is reconciled. Ask the other system by intent " +
            "'$intentId', then record what it says with completeStep ({\"v\":1,\"result\":<value>}) or failStep. " +
            "Do not retry under a new identity.",
    )

@OptIn(ExperimentalKaitApi::class)
private fun boundToConflict(runId: String, step: StepKey, recorded: String?, requested: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E133",
        "Durable step '${step.id}' version ${step.version} of run '$runId' is recorded for other input " +
            "(recorded boundTo ${recorded ?: "missing"}, this call $requested), so the block did not run and no " +
            "recorded result was returned. A step id and version are one piece of work on one input: for new input " +
            "use a new step id or version, or a new run id; a step left started must be reconciled first. A record " +
            "without boundTo was written by hand or by an earlier alpha, which this alpha does not migrate.",
    )

@OptIn(ExperimentalKaitApi::class)
private fun <T> recordedResult(runId: String, step: StepKey, payload: JsonElement, serializer: KSerializer<T>): T {
    val result = (payload as? JsonObject)
        ?.takeIf { (it["v"] as? JsonPrimitive)?.let { v -> !v.isString && v.intOrNull == 1 } == true }
        ?.get("result")
        ?: throw undecodableResult(runId, step, serializer, "it is not in that shape", null)
    return try {
        Json.decodeFromJsonElement(serializer, result)
    } catch (e: Exception) {
        throw undecodableResult(runId, step, serializer, "its result does not decode with the step's serializer", e)
    }
}

@OptIn(ExperimentalKaitApi::class)
private fun undecodableResult(
    runId: String,
    step: StepKey,
    serializer: KSerializer<*>,
    problem: String,
    cause: Throwable?,
): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E132",
    "Durable step '${step.id}' version ${step.version} of run '$runId' has a recorded result that cannot be read as " +
        "${serializer.descriptor.serialName}, so it was not returned and the step was not run again. durableStep " +
        "records {\"v\":1,\"result\":<value>}, the value encoded by the step's serializer, and $problem. Record a " +
        "reconciled result in that shape. A recorded result is final: correct it in the store itself.",
    cause,
)

@OptIn(ExperimentalKaitApi::class)
private fun unencodableResult(
    runId: String,
    step: StepKey,
    serializer: KSerializer<*>,
    cause: Throwable,
): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E132",
    "Durable step '${step.id}' version ${step.version} of run '$runId' returned a value that " +
        "${serializer.descriptor.serialName} cannot encode, so no result was recorded. The block ran and its effect " +
        "may have happened, so the step stays started and is not run again (KAIT-E126 on the next call). Make the " +
        "step return a value its serializer encodes, such as a finite number; then check the other system and record " +
        "what you find with completeStep as {\"v\":1,\"result\":<value>} or with failStep.",
    cause,
)

private fun recordedMessage(error: JsonElement): String =
    ((error as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
        ?: (error as? JsonPrimitive)?.contentOrNull
        ?: error.toString()

/**
 * The run scope's model port: [call] sends one request; given a chunk sink it streams, sending text as it arrives
 * and then one last chunk with the call's tool calls, usage, finish reason and refusal. A failure is thrown to the
 * collector after every chunk sent before it, so text streamed before a dropped connection is not lost.
 */
@OptIn(ExperimentalKaitApi::class)
private fun managedModelPort(
    coroutines: ScopeCoroutines,
    call: suspend (ModelPortRequest, (suspend (ModelChunk) -> Unit)?) -> ModelResponse,
): ModelPort =
    object : ModelPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override suspend fun complete(request: ModelPortRequest): ModelResponse {
            coroutines.check("model port", "the model was not called")
            return call(request, null)
        }

        override fun stream(request: ModelPortRequest): Flow<ModelChunk> = flow {
            coroutines.check("model port", "the model was not called")
            coroutineScope {
                val chunks = Channel<ModelChunk>(Channel.BUFFERED)
                val failure = AtomicReference<Throwable?>()
                val producer = launch {
                    try {
                        call(request) { chunk -> chunks.send(chunk) }
                    } catch (e: Throwable) {
                        failure.set(e)
                    } finally {
                        chunks.close()
                    }
                }
                try {
                    for (chunk in chunks) emit(chunk)
                } catch (e: Throwable) {
                    producer.cancel()
                    throw e
                }
                producer.join()
                failure.get()?.let { throw it }
            }
        }
    }

/** The last chunk of a streamed port call: everything the call returned except the text already streamed. */
private fun finalChunk(response: ModelResponse): ModelChunk =
    ModelChunk(toolCalls = response.message.toolCalls, usage = response.usage, finishReason = response.finishReason)
        .withRefusalDelta(response.refusal)

@OptIn(ExperimentalKaitApi::class)
private fun managedToolPort(
    specs: List<ToolSpec>,
    coroutines: ScopeCoroutines,
    callTool: suspend (ToolCall, Int, Int) -> ToolResult,
): ToolPort =
    object : ToolPort {
        override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Managed
        override val tools: List<ToolSpec> = specs
        override suspend fun call(call: ToolCall, step: Int, index: Int): ToolResult {
            require(step >= 0 && index >= 0) { "step and index must not be negative; got step $step, index $index." }
            coroutines.check("tool port", "the tool did not run")
            return callTool(call, step, index)
        }
    }

/** The coroutines of one run scope; its managed ports run only inside them, where the deadline and limits apply. */
internal class ScopeCoroutines(private val runId: String) {
    @Volatile
    private var root: Job? = null

    @Volatile
    private var closed = false

    fun open(job: Job) {
        root = job
    }

    fun close() {
        closed = true
    }

    suspend fun check(port: String, notDone: String) {
        val scope = root
        val caller = currentCoroutineContext()[Job]
        if (!closed && scope != null && caller != null && (caller === scope || scope.isAncestorOf(caller))) return
        throw KaitConfigurationException(
            "KAIT-E125",
            "The $port of run scope '$runId' was called after the scope returned or from a coroutine outside it " +
                "(another CoroutineScope, GlobalScope, runBlocking or NonCancellable), where the run's deadline, " +
                "budget and provider attempt limit cannot bound it, so $notDone. Call the port from the runScope " +
                "block or from coroutines it starts, such as coroutineScope { async { } }, before the block returns.",
        )
    }

    private fun Job.isAncestorOf(job: Job): Boolean = children.any { it === job || it.isAncestorOf(job) }
}

@OptIn(ExperimentalKaitApi::class)
internal class DurableRunState(
    val store: ExecutionStore,
    val runId: String,
) {
    val mutex: Mutex = Mutex()
    var version: Long = RunSnapshot.NO_VERSION

    /** Names this scope as the owner of the approval steps it starts. */
    val owner: String = java.util.UUID.randomUUID().toString()

    /**
     * Loads the run, creating it when it was never saved; the first load fixes the version this scope writes against.
     * A run this scope holds a version of and the store no longer has (finished and evicted, or deleted) is
     * `RunNotFound`, never created again: a new run under its id has none of its step records, so a write that already
     * ran would run again.
     */
    suspend fun loadOrCreate(): StoredRun {
        val stored = store.loadRun(runId)
        if (stored == null) {
            if (version != RunSnapshot.NO_VERSION) {
                throw ExecutionConflictException(
                    runId, ExecutionConflictReason.RunNotFound, expectedVersion = version, actualVersion = RunSnapshot.NO_VERSION,
                )
            }
            val state = JsonObject(emptyMap())
            version = store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            return StoredRun(RunSnapshot(runId, RunStatus.Running, state, version), emptyList(), emptyList())
        }
        if (version == RunSnapshot.NO_VERSION) version = stored.run.version
        return stored
    }
}

/**
 * A run's token counts in Long, so budgets compare past [Int.MAX_VALUE]; [usage] is the public view, each count
 * saturating at [Int.MAX_VALUE].
 */
internal class TokenTotals(val input: Long = 0, val output: Long = 0) {
    val total: Long get() = input + output

    val usage: Usage get() = Usage(saturated(input), saturated(output))

    operator fun plus(usage: Usage): TokenTotals = TokenTotals(input + usage.inputTokens, output + usage.outputTokens)

    operator fun plus(other: TokenTotals): TokenTotals = TokenTotals(input + other.input, output + other.output)

    /** These totals, raised to [usage] where a hook reported more. */
    fun atLeast(usage: Usage): TokenTotals =
        TokenTotals(maxOf(input, usage.inputTokens.toLong()), maxOf(output, usage.outputTokens.toLong()))

    fun cost(pricing: TokenPricing): Double =
        (input * pricing.inputPerMillionTokens + output * pricing.outputPerMillionTokens) / 1_000_000

    private fun saturated(count: Long): Int = count.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
}

@OptIn(ExperimentalKaitApi::class)
internal class LoopRun(
    runId: String,
    private val modelCalls: RunModelCalls? = null,
    val providerAttempts: AtomicInteger = AtomicInteger(0),
    val tokens: AtomicReference<TokenTotals> = AtomicReference(TokenTotals()),
) : KaitRun(runId) {
    @ExperimentalKaitApi
    override suspend fun callModel(request: ModelRequest): ModelResponse =
        (modelCalls ?: throw RunModelCalls.outsideRun(runId)).call(request, runId)

    override fun providerAttemptCount(): Int = providerAttempts.get()
}

internal class RunModelCalls(
    private val metered: suspend (ModelRequest) -> Pair<ModelResponse, Usage>,
) {
    private val pending = AtomicReference(TokenTotals())

    @Volatile
    private var open = true

    suspend fun call(request: ModelRequest, runId: String): ModelResponse {
        if (!open) throw outsideRun(runId)
        val (response, usage) = metered(request)
        pending.updateAndGet { it + usage }
        return response
    }

    fun drain(): TokenTotals = pending.getAndSet(TokenTotals())

    fun close() {
        open = false
    }

    companion object {
        fun outsideRun(runId: String): KaitConfigurationException = KaitConfigurationException(
            "KAIT-E125",
            "KaitRun.callModel was called outside run '$runId', after the run ended, so " +
                "its usage, budget, and provider attempts could not be counted and the " +
                "model was not called. Call it while the run is active: from a hook, " +
                "wrapModelCall, wrapToolCall, or a tool, not from a coroutine that " +
                "outlives the run.",
        )
    }
}

@OptIn(ExperimentalKaitApi::class)
internal class LoopTurn : ModelTurn {
    var feedback: String? = null
    var misuse: String? = null
    var closed: Boolean = false

    @ExperimentalKaitApi
    override fun reask(feedback: String): Nothing {
        if (closed) {
            throw KaitConfigurationException(
                "KAIT-E122",
                "reask(feedback) was called after its afterModel hook returned. " +
                    "Call reask(feedback) inside afterModel, while judging the answer.",
            )
        }
        if (feedback.isBlank()) {
            misuse = "reask(feedback) needs the reason the answer was rejected. " +
                "Pass non-blank feedback, for example reask(\"Answer in one sentence.\")."
        } else {
            this.feedback = feedback
        }
        throw Reasked()
    }
}

internal class Reasked : RuntimeException(null, null, false, false)

private fun blankedAnswer(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "afterModel deleted or blanked the model's answer, so the " +
        "run would succeed with an empty reply. Keep an assistant " +
        "message, rewrite its text, or call reask(feedback) to " +
        "reject the answer explicitly.",
)

private fun reaskOnStream(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "reask(feedback) was called on a stream, but the " +
        "rejected text was already sent as tokens. Set " +
        "streamOnlyAcceptedText = true in createAgent { } " +
        "so text is sent only after afterModel accepts it, " +
        "or use invoke instead of stream.",
)

private fun unansweredUserMessage(): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E122",
    "afterModel left a user message after the model's answer; " +
        "it would never be answered. Call reask(feedback) " +
        "inside afterModel to ask the model again.",
)

/** How many messages of [messages] that are not [discarded] come after [message]; none when it is not there. */
private fun visibleAfter(messages: List<Message>, discarded: List<Message>, message: Message): Int {
    val at = messages.indexOfFirst { it === message }
    if (at < 0) return 0
    return (at + 1 until messages.size).count { index -> discarded.none { it === messages[index] } }
}

/**
 * Where a rejected answer or its feedback goes back into [messages] after beforeModel replaced them: before the
 * [newer] messages that are not [discarded] and came after it, so it never follows evidence newer than itself.
 */
private fun positionBefore(messages: List<Message>, discarded: List<Message>, newer: Int): Int {
    var position = messages.size
    var seen = 0
    while (position > 0 && seen < newer) {
        position--
        if (discarded.none { it === messages[position] }) seen++
    }
    return position
}

/** The outputs recorded for the tool calls of a rejected answer, which never run. */
private fun notExecuted(toolCalls: List<ToolCall>): List<Message.ToolOutput> = toolCalls.map { call ->
    Message.ToolOutput(
        call.id,
        "Not executed: the answer was rejected. " +
            "Answer the feedback first.",
        isError = true,
        toolName = call.name,
    )
}

/** The encoded [OperationId.ToolCall] of call [index] of model step [step] in run [runId]. */
internal fun operationIdFor(runId: String, step: Int, index: Int): String = OperationId.ToolCall(runId, step, index).encoded

/**
 * Marks the coroutines of durable step [stepKey] of the run scope that holds [state], inside the durable step
 * [enclosing] when there is one. Every write the runtime settles in these coroutines is seen here, whichever agent,
 * run or scope made it; a coroutine that does not inherit this context is not.
 */
internal class DurableStepElement(
    val state: DurableRunState,
    val step: StepKey,
    private val enclosing: DurableStepElement?,
) : AbstractCoroutineContextElement(Key) {

    private val firstUnknownWrite = java.util.concurrent.atomic.AtomicReference<Pair<String, String>?>(null)

    /** Tool name and idempotency key of the first write in this step, nested runs and steps included, that ended Unknown. */
    val unknownWrite: Pair<String, String>? get() = firstUnknownWrite.get()

    fun noteUnknownWrite(toolName: String, key: String) {
        firstUnknownWrite.compareAndSet(null, toolName to key)
        enclosing?.noteUnknownWrite(toolName, key)
    }

    companion object Key : CoroutineContext.Key<DurableStepElement>
}

private fun undeclaredWriteKey(toolName: String, operationId: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E218",
        "Write tool '$toolName' declares repeat = WriteRepeat.NewWrite and was called through the tool port " +
            "of a run scope with an execution store, outside durableStep, so it was not executed: its key would be " +
            "the operation id '$operationId', and a resumed run can name a different write at that step and index, " +
            "which a system that deduplicates on the key would answer with the earlier write's result. To fix it, " +
            "pass idempotencyKey = { input, context -> ... } returning a stable key derived from the call, or call " +
            "the write inside durableStep, whose record keeps it from running again.",
    )

/**
 * Errors the run must not turn into a tool result: the JVM is out of memory or broken, or a class failed to link.
 * A [StackOverflowError] has unwound by the time it is caught, so it is treated like any other failure.
 */
internal fun isFatal(error: Throwable): Boolean =
    (error is VirtualMachineError && error !is StackOverflowError) ||
        error is LinkageError ||
        error.javaClass.name == "java.lang.ThreadDeath"

/** Remembers which call each operation id of one run scope named, so one id never covers two different calls. */
internal class OperationIds {
    private val calls = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

    fun claim(operationId: String, call: ToolCall) {
        val fingerprint = call.name to canonicalArgumentsHash(call.arguments)
        val previous = calls.putIfAbsent(operationId, fingerprint) ?: return
        if (previous != fingerprint) {
            throw KaitConfigurationException(
                "KAIT-E215",
                "Operation id '$operationId' was already used in this run scope for a different call " +
                    "(tool '${previous.first}'), so tool '${call.name}' was not executed: the id is a write's " +
                    "idempotency key, and reusing it would make the second write look like a retry of the " +
                    "first. Give each tool call its own step and index; repeat a step and index only to " +
                    "repeat the same call.",
            )
        }
    }
}
