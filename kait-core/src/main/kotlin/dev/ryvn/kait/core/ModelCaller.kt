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
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.Usage
import kotlinx.coroutines.CancellationException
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
    private val files: AgentFiles,
) {
    private val systemPrompt: String? = spec.systemPrompt
    private val dynamicSystemPrompt = spec.dynamicSystemPrompt
    private val streamOnlyAcceptedText: Boolean = spec.streamOnlyAcceptedText
    private val maxProviderAttempts: Int = spec.maxProviderAttempts
    private val modelCallTimeout: Duration? = spec.modelCallTimeout
    private val cleanupTimeout: Duration? = spec.cleanupTimeout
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
     * Sends [request] through [chain] and returns the response with the usage of every attempt that gave one; what a
     * failed attempt used is charged to the run when it fails. [onSent] gets the request each layer passes on;
     * [beforeAttempt] runs before anything of an attempt is counted or recorded, and what it throws keeps it from being made;
     * [beforeSend] runs once an attempt was counted and within every limit, before the provider is asked, and what it
     * throws keeps the attempt from being sent.
     */
    suspend fun callModel(
        request: ModelRequest,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        chain: List<AgentMiddleware<C>> = middleware,
        beforeAttempt: (suspend () -> Unit)? = null,
        beforeSend: (suspend () -> Unit)? = null,
        reading: ToolSpec? = null,
        onSent: (ModelRequest) -> Unit = {},
    ): Pair<ModelResponse, Usage?> {
        val providerUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        val lastProviderUsage = java.util.concurrent.atomic.AtomicReference<Usage?>(null)
        val lastProvider = java.util.concurrent.atomic.AtomicReference<ModelResponse?>(null)
        val budgets = chain.filterIsInstance<BudgetMiddleware<*>>()
        val charged = java.util.concurrent.atomic.AtomicBoolean(false)
        // The call's events in its run's record, when the run keeps one; its start, with the tools the request has after
        // every middleware, is recorded before the provider is asked.
        val trace = (currentCoroutineContext()[KaitRun] as? LoopRun)?.recorder?.let { ModelTrace(it, request) }
        val provider: suspend (ModelRequest) -> ModelResponse = { passed ->
            val req = passed.keeping(reading)
            currentCoroutineContext().ensureActive()
            beforeAttempt?.invoke()
            onSent(req)
            trace?.started(req)
            RunBudget.check()
            // A child run asks its model only while every run above it is still held by this worker.
            currentCoroutineContext()[ChildAncestry]?.check()
            val run = currentCoroutineContext()[KaitRun] as? LoopRun
            // The budgets were checked before the call; a failed attempt of it may have used up what was left.
            if (charged.get() && run != null) for (budget in budgets) budget.check(run.tokens.get() + (providerUsage.get() ?: Usage()))
            val totals = StoredCharges(run?.storedBudgets.orEmpty(), cleanupTimeout).also { it.check() }
            if (run != null && run.providerAttempts.incrementAndGet() > maxProviderAttempts) {
                throw LimitExceededException(
                    "Run '${run.countedRunId}' reached its limit of $maxProviderAttempts provider attempts " +
                        "(maxProviderAttempts, retries and child agents included), so the model was not asked again. " +
                        "Find out what used them: retries of a failing provider, a model that keeps asking for tools, or " +
                        "child agents. Raise maxProviderAttempts in createAgent { } only when the task needs more.",
                )
            }
            // A child run spends its parents' limits with its own: they are counted and checked before the child asks.
            run?.above?.let { above ->
                above.count(run.spent)
                above.check()
            }
            beforeSend?.invoke()
            val bound = modelCallTimeout
            val received = ReceivedAnswer()
            val send: suspend () -> ModelResponse = {
                val answer = if (emit != null) {
                    collectStream(req, emit, bound, received)
                } else if (bound == null) {
                    req.model.complete(req).also(received::whole)
                } else {
                    withTimeoutOrNull(bound) { req.model.complete(req).also(received::whole) }
                        ?: throw KaitTimeoutException(bound, perModelCall = true)
                }
                withinArgumentLimits(answer)
            }
            val answered = try {
                // An answer that came after the cancellation is never used, so what it used is charged as a failed attempt's.
                whileRunning(MODEL_CALL_RUNNING) { withElement(MessageFileReader(files, run)) { trace?.attempt(send) ?: send() } }.also { currentCoroutineContext().ensureActive() }
            } catch (e: Throwable) {
                if (chargeFailed(run, budgets, received, e, req.messages)) {
                    charged.set(true)
                    received.response().let { totals.chargeFailed(e, it.usage, req.messages, it.message) }
                }
                throw e
            }
            val response = run?.above?.estimated(answered, req.messages) ?: answered
            response.usage?.let { reported ->
                lastProviderUsage.set(reported)
                providerUsage.updateAndGet { current -> (current ?: Usage()) + reported }
            }
            RunBudget.charge(budgetedUsage(answered.usage, req.messages, answered.message, TokenEstimator.Approximate))
            totals.charge(answered.usage, req.messages, answered.message)
            lastProvider.set(response)
            response
        }
        val ask: suspend () -> ModelResponse = {
            val entered = CallContext(currentCoroutineContext())
            var handler = provider
            for (mw in chain.asReversed()) {
                val next = handler
                handler = { req ->
                    onSent(req.keeping(reading))
                    trace?.passedOn = req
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
            // A call that was refused before its first attempt never began.
            if (!e.isStopRefusal || trace?.begun == true) trace?.failed(e)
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
        trace?.completed(total, response.message.toolCalls.size)
        return response to total
    }

    /**
     * Charges [run] and every enclosing withBudget scope what an attempt of [sent] that failed with [error] is known to have
     * used: what the provider reported, or an estimate when it had begun to answer or was cut off while it might. A budget
     * counts the estimate; the run's own usage has it only under one. False for an attempt that is not known to have used
     * anything, as one the provider refused.
     */
    private suspend fun chargeFailed(
        run: LoopRun?,
        budgets: List<BudgetMiddleware<*>>,
        received: ReceivedAnswer,
        error: Throwable,
        sent: List<Message>,
    ): Boolean {
        if (!received.begun && error !is CancellationException && (error as? KaitTimeoutException)?.perModelCall != true) return false
        val partial = received.response()
        RunBudget.charge(budgetedUsage(partial.usage, sent, partial.message, TokenEstimator.Approximate))
        val counted = budgets.firstOrNull()?.estimated(partial, sent) ?: run?.above?.estimated(partial, sent) ?: partial
        counted.usage?.let { used -> run?.tokens?.updateAndGet { it + used } }
        return true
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
        answer: ReceivedAnswer,
    ): ModelResponse {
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
                    answer.add(chunk)
                    if (chunk.textDelta.isNotEmpty() && !streamOnlyAcceptedText) {
                        currentCoroutineContext()[StreamEmission]?.emitted?.set(true)
                        emit(AgentEvent.Token(chunk.textDelta))
                    }
                }
            } finally {
                producer.cancel()
            }
        }
        return answer.response()
    }

    fun runModelCalls(context: C): RunModelCalls = RunModelCalls { request ->
        val (response, providerUsage) = withContext(StreamEmission()) {
            callModel(request, context, emit = null, chain = retryMiddleware)
        }
        response to (providerUsage ?: response.usage ?: Usage())
    }
}

/** What an answer brought so far, all of one that was not streamed, which stays readable when the attempt fails. */
private class ReceivedAnswer {
    private var whole: ModelResponse? = null
    private val text = StringBuilder()
    private val refusal = StringBuilder()
    private var toolCalls: List<ToolCall> = emptyList()
    private var usage: Usage? = null
    private var finishReason = FinishReason.Stop

    /** True once the provider sent anything of the answer or reported usage; an empty heartbeat is neither. */
    val begun: Boolean get() = whole != null || usage != null || text.isNotEmpty() || refusal.isNotEmpty() || toolCalls.isNotEmpty()

    fun add(chunk: ModelChunk) {
        text.append(chunk.textDelta)
        chunk.refusalDelta?.let { refusal.append(it) }
        if (chunk.toolCalls.isNotEmpty()) toolCalls = chunk.toolCalls
        if (chunk.usage != null) usage = chunk.usage
        chunk.finishReason?.let { finishReason = it }
    }

    fun whole(answer: ModelResponse) {
        whole = answer
    }

    fun response(): ModelResponse {
        whole?.let { return it }
        val ended = if (toolCalls.isNotEmpty() && finishReason == FinishReason.Stop) FinishReason.ToolCalls else finishReason
        return ModelResponse(Message.Assistant(text.toString(), toolCalls), usage, ended)
            .withRefusal(refusal.toString().takeIf { it.isNotEmpty() })
    }
}

/** [answer] with each tool call held to the argument limits, before the run records, hashes or stores the call. */
private fun withinArgumentLimits(answer: ModelResponse): ModelResponse {
    val calls = answer.message.toolCalls
    val held = calls.map { it.withinArgumentLimits() }
    // Compared by identity: equality would walk the arguments the limit is there for.
    return if (calls.indices.all { calls[it] === held[it] }) answer else answer.withMessage(answer.message.withToolCalls(held))
}

/**
 * This request with the tool [reading], which a middleware that picks tools by name left out: a cut output in it tells the
 * model to call that tool. A request without any tool stays without: a middleware that takes them all away wants an answer.
 */
private fun ModelRequest.keeping(reading: ToolSpec?): ModelRequest =
    if (reading == null || tools.isEmpty() || tools.any { it.name == reading.name }) this else withTools(tools + reading)
