@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunBudget
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration

/**
 * The agent's calls to its model: the messages a request carries, the wrapModelCall chain of [middleware] around each
 * provider attempt, and a streamed reply collected into one response.
 */
internal class ModelCaller<C>(
    spec: AgentSpec<C>,
    private val middleware: List<AgentMiddleware<C>>,
) {
    private val systemPrompt: String? = spec.systemPrompt
    private val dynamicSystemPrompt = spec.dynamicSystemPrompt
    private val streamOnlyAcceptedText: Boolean = spec.streamOnlyAcceptedText
    private val maxProviderAttempts: Int = spec.maxProviderAttempts
    private val modelCallTimeout: Duration? = spec.modelCallTimeout
    private val retryMiddleware: List<AgentMiddleware<C>> = middleware.filter { it is RetryMiddleware<*> }

    /** [messages] as a request carries them: the [systemMessages] before them. */
    suspend fun requestMessages(
        messages: List<Message>,
        responseSchema: kotlinx.serialization.json.JsonObject?,
        context: C,
        state: AgentState,
    ): List<Message> = systemMessages(responseSchema, context, state) + messages

    /** The system messages of a request at [state]: the agent's prompts, then the reply schema's when it has one. */
    suspend fun systemMessages(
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
        return prefix
    }

    /**
     * Sends [request] through [chain] and returns the response with the usage of every attempt. [onSent] gets the
     * request each layer passes on; [beforeSend] runs once an attempt was counted and within every limit, before the
     * provider is asked, and what it throws keeps the attempt from being sent.
     */
    suspend fun callModel(
        request: ModelRequest,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        chain: List<AgentMiddleware<C>> = middleware,
        beforeSend: (suspend () -> Unit)? = null,
        onSent: (ModelRequest) -> Unit = {},
    ): Pair<ModelResponse, Usage?> {
        val providerUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        val lastProviderUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        val lastProvider = java.util.concurrent.atomic.AtomicReference<ModelResponse?>(null)
        // The call's events in its run's record, when the run keeps one; recorded before the provider is asked.
        val trace = (currentCoroutineContext()[KaitRun] as? LoopRun)?.recorder?.let { ModelTrace(it, request.step) }
        trace?.started()
        val provider: suspend (ModelRequest) -> ModelResponse = { req ->
            currentCoroutineContext().ensureActive()
            onSent(req)
            RunBudget.check()
            // A child run asks its model only while every run above it is still held by this worker.
            currentCoroutineContext()[ChildAncestry]?.check()
            val run = currentCoroutineContext()[KaitRun] as? LoopRun
            if (run != null && run.providerAttempts.incrementAndGet() > maxProviderAttempts) {
                throw LimitExceededException(
                    "Provider attempt limit of $maxProviderAttempts reached for " +
                        "this run (retries included). Raise maxProviderAttempts " +
                        "in createAgent { } or reduce retries.",
                )
            }
            // A child run spends its parents' limits with its own: they are counted and checked before the child asks.
            run?.above?.let { above ->
                above.count(run.spent)
                above.check()
            }
            beforeSend?.invoke()
            val bound = modelCallTimeout
            val send: suspend () -> ModelResponse = {
                val answer = if (emit != null) {
                    collectStream(req, emit, bound)
                } else if (bound == null) {
                    req.model.complete(req)
                } else {
                    withTimeoutOrNull(bound) { req.model.complete(req) }
                        ?: throw KaitTimeoutException(bound, perModelCall = true)
                }
                withinArgumentLimits(answer)
            }
            val answered = whileRunning(MODEL_CALL_RUNNING) { trace?.attempt(send) ?: send() }
            val response = run?.above?.estimated(answered, req.messages) ?: answered
            response.usage?.let { reported ->
                lastProviderUsage.set(reported)
                providerUsage.updateAndGet { current -> (current ?: Usage()) + reported }
            }
            RunBudget.charge(budgetedUsage(answered.usage, req.messages, answered.message, TokenEstimator.Approximate))
            lastProvider.set(response)
            response
        }
        val ask: suspend () -> ModelResponse = {
            val entered = CallContext(currentCoroutineContext())
            var handler = provider
            for (mw in chain.asReversed()) {
                val next = handler
                handler = { req ->
                    onSent(req)
                    mw.wrapModelCall(req, context) { inner -> entered.run { next(inner) } }
                }
            }
            handler(request)
        }
        var callContext: CoroutineContext = EmptyCoroutineContext
        // The retry middleware reads the call's trace here; a call that records nothing hides an outer call's trace.
        if (trace != null || currentCoroutineContext()[ModelCallTrace] != null) callContext += ModelCallTrace(trace)
        if (emit != null) callContext += StreamEmission()
        val returned = try {
            if (callContext == EmptyCoroutineContext) ask() else withContext(callContext) { ask() }
        } catch (e: Throwable) {
            trace?.failed(e)
            throw ownFailure(e, "A model call, in its ChatModel or a wrapModelCall middleware,")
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
        trace?.completed(total)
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

    fun runModelCalls(context: C): RunModelCalls = RunModelCalls { request ->
        val (response, providerUsage) = withContext(StreamEmission()) {
            callModel(request, context, emit = null, chain = retryMiddleware)
        }
        response to (providerUsage ?: response.usage ?: Usage())
    }
}

/** [answer] with each tool call held to the argument limits, before the run records, hashes or stores the call. */
private fun withinArgumentLimits(answer: ModelResponse): ModelResponse {
    val calls = answer.message.toolCalls
    val held = calls.map { it.withinArgumentLimits() }
    // Compared by identity: equality would walk the arguments the limit is there for.
    return if (calls.indices.all { calls[it] === held[it] }) answer else answer.withMessage(answer.message.withToolCalls(held))
}
