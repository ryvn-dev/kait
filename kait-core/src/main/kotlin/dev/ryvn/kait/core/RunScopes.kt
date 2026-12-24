@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.AnswerRejectedException
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * The run scopes of [agent]: [runScopeImpl] runs a block with the scope's managed model and tool ports, between the
 * beforeAgent and afterAgent hooks of [middleware], under the run timeout.
 */
internal class RunScopes<C>(
    spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
    private val toolSpecs: List<ToolSpec>,
    private val toolsByName: Map<String, Tool>,
    private val toolPipeline: ToolPipeline<C>,
    private val modelCaller: ModelCaller<C>,
    private val agent: LoopAgent<C>,
    private val configurationIn: (ExecutionStore) -> AgentConfiguration,
) {
    private val model: ChatModel = spec.model
    private val agentStore: ExecutionStore? = spec.executionStore
    private val timeout: Duration? = spec.timeout
    private val temperature: Double? = spec.temperature
    private val maxReasks: Int = spec.maxReasks
    private val streamOnlyAcceptedText: Boolean = spec.streamOnlyAcceptedText
    private val cleanupTimeout: Duration? = spec.cleanupTimeout
    private val limitNames = limitNamesByCounter(middleware)

    suspend fun <T> runScopeImpl(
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
        val modelCalls = modelCaller.runModelCalls(context)
        fun scopeUsage(): Usage {
            val drained = modelCalls.drain()
            return tokens.updateAndGet { it + drained }.usage
        }
        val step = java.util.concurrent.atomic.AtomicInteger(0)
        val offered = java.util.concurrent.ConcurrentHashMap<Int, Set<String>>()
        val cutOff = java.util.concurrent.ConcurrentHashMap<Int, Set<String>>()
        val operationIds = OperationIds()
        val coroutines = ScopeCoroutines(id)
        val durable = executionStore?.let { DurableRunState(it, id, currentCoroutineContext()) { configurationIn(it) } }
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
            tools = managedToolPort(toolSpecs, coroutines) { requested, callStep, index ->
                val call = requested.withinArgumentLimits()
                val inStep = currentCoroutineContext()[DurableStepElement]?.takeIf { it.state === durable }
                val reading = currentCoroutineContext()[ReadStepElement]?.takeIf { it.state === durable }
                val operationId = OperationId.ToolCall(id, callStep, index, reading?.step ?: inStep?.step).encoded
                // The block of a read step may run again and make another call here; no write runs in it to share the key.
                if (reading == null) operationIds.claim(operationId, call)
                val reply = if (cutOff[callStep]?.contains(call.id) == true) ToolCallReply.Truncated else ToolCallReply.Complete
                val place = when {
                    durable == null -> ToolPortPlace.Volatile
                    inStep == null && reading == null -> ToolPortPlace.StoredOutsideStep
                    else -> ToolPortPlace.StoredInStep
                }
                toolPipeline.execute(
                    ToolInvocation.port(call, context, operationId, CallPosition(callStep, index), place, reply, offered[callStep], emit),
                )
            },
            usageOf = ::scopeUsage,
            modelCalls = modelCalls,
            durable = durable,
            approvalCalls = ApprovalCalls(approvalLease(timeout)) { call, step, beforeRun ->
                toolPipeline.execute(ToolInvocation.approvedPort(call, context, step, beforeRun))
            },
            hooks = hooks,
            turnSteps = TurnSteps(agent, context),
        )
        val outcome = RunOutcome<T>()
        val body: suspend () -> T = {
            try {
                val run = LoopRun(
                    id, modelCalls, tokens = tokens, recorder = durable?.recorder, limitNames = limitNames,
                    storedBudgets = storedBudgets(middleware, context, durable?.store ?: agentStore),
                )
                withContext(run + (durable?.leaseCheck() ?: EmptyCoroutineContext)) {
                    coroutines.open(coroutineContext.job)
                    val returned = try {
                        outcome.keep(hooks.run { scope.block().also { outcome.decide(currentCoroutineContext().isActive) } })
                            .also { durable?.restAfterScope() }
                    } catch (e: Throwable) {
                        if (durable != null && e !is CancellationException && !isFatal(e)) {
                            try {
                                durable.restAfterScope()
                            } catch (unsaved: Exception) {
                                if (unsaved !== e) e.addSuppressed(unsaved)
                            }
                        }
                        durable?.let { it.recorder?.exit(it.version, e) }
                        throw e
                    }
                    durable?.let { it.recorder?.exit(it.version, null) }
                    returned
                }
            } finally {
                coroutines.close()
                modelCalls.close()
            }
        }
        return outcome.under { withRunDeadline(timeout, body) }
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
            for (mw in middleware) {
                currentCoroutineContext().ensureActive()
                mw.beforeAgent(snapshot(), context)
            }
            currentCoroutineContext().ensureActive()
            value = block()
        } catch (e: Throwable) {
            failure = ownFailure(e, "The run scope's block, a store call or a beforeAgent, beforeModel or afterModel hook")
        }
        val coroutine = currentCoroutineContext()
        val timeout = coroutine[RunDeadline]?.timeout()
        val run = coroutine[KaitRun]
        val end = when {
            failure == null -> RunEnd.Completed(
                AgentResult("", emptyList(), usageOf(), FinishReason.Stop)
                    .withRunId(run?.runId ?: "")
                    .withProviderAttempts(run?.providerAttemptCount() ?: 0),
            )
            failure is TimeoutCancellationException && timeout != null && !coroutine.isActive -> RunEnd.Failed(timeout)
            failure is CancellationException -> RunEnd.Cancelled
            else -> RunEnd.Failed(failure)
        }
        val afterFailure = afterAgentHooks(middleware, cleanupTimeout, end, context, ::snapshot) { _, _ -> }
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
                currentCoroutineContext().ensureActive()
                messages = mw.beforeModel(AgentState(messages, callStep ?: step.get(), usageOf()), context).messages
            }
            val thisStep = callStep ?: step.getAndIncrement().also { callStep = it }
            val request = ModelRequest(
                model = model,
                messages = modelCaller.requestMessages(messages, null, context, AgentState(messages, thisStep, usageOf())),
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
            val (response, providerUsage) = modelCaller.callModel(request, context, emit = tokens) { sent ->
                val shown = sent.tools.map { it.name }.toSet()
                offered.merge(thisStep, shown) { current, next -> next intersect current }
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
                currentCoroutineContext().ensureActive()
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
}
