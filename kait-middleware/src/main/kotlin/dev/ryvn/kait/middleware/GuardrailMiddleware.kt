@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.GuardrailStage
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import kotlinx.coroutines.currentCoroutineContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Verdict of a guardrail check: [Pass] lets the text through, [Tripwire] blocks it. */
public sealed interface GuardrailResult {
    /** The checked text is allowed. */
    public data object Pass : GuardrailResult

    /**
     * The checked text is blocked; [reason] is surfaced in the thrown `GuardrailTripwireException`, never the checked
     * text. A plain class, so a field can be added later.
     */
    public class Tripwire(
        /** Why the text was blocked; never the checked text itself. */
        public val reason: String,
    ) : GuardrailResult {
        override fun equals(other: Any?): Boolean = other is Tripwire && reason == other.reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Tripwire(reason=$reason)"
    }
}

/**
 * Checks the text of the latest user message with [check] before the run; content parts are not checked, so what a picture,
 * PDF or sound file of the message says reaches the model unchecked. A run that starts with no user message, such as a run
 * scope, checks instead the latest user message of each model call's request before it is sent, each distinct text once per
 * run, and skips a request with none. A [GuardrailResult.Tripwire] throws [GuardrailTripwireException] (stage
 * [GuardrailStage.Input]) before the model call; a blank [name] throws IllegalArgumentException.
 */
public fun <C> inputGuardrailMiddleware(
    name: String,
    check: suspend (String) -> GuardrailResult,
): AgentMiddleware<C> = InputGuardrailMiddleware(name) { text, _ -> check(text) }

/** Like the overload above; [check] also receives the run context. */
public fun <C> inputGuardrailMiddleware(
    name: String,
    check: suspend (String, C) -> GuardrailResult,
): AgentMiddleware<C> = InputGuardrailMiddleware(name, check)

/**
 * Checks every final answer with [check]; responses that call tools are skipped, and a blank [name] throws
 * IllegalArgumentException.
 * A [GuardrailResult.Tripwire] throws [GuardrailTripwireException] (stage
 * [GuardrailStage.Output]) and is never retried; its message names the guardrail
 * and the reason, never the checked text.
 *
 * Under `invoke` a blocked answer is never returned. Under `stream()` the check runs
 * after the response is complete, so by default its `Token` events were already
 * delivered and the flow throws instead of emitting `Completed`. Set
 * `streamOnlyAcceptedText = true` on the agent when a client must never see
 * blocked text: the text is then held until the check passes. That builder
 * property is experimental, so setting it needs
 * `@OptIn(ExperimentalKaitApi::class)`.
 */
public fun <C> outputGuardrailMiddleware(
    name: String,
    check: suspend (String) -> GuardrailResult,
): AgentMiddleware<C> = OutputGuardrailMiddleware(name) { text, _ -> check(text) }

/** Like the overload above; [check] also receives the run context. */
public fun <C> outputGuardrailMiddleware(
    name: String,
    check: suspend (String, C) -> GuardrailResult,
): AgentMiddleware<C> = OutputGuardrailMiddleware(name, check)

internal class InputGuardrailMiddleware<C>(
    private val name: String,
    private val check: suspend (String, C) -> GuardrailResult,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

    init {
        require(name.isNotBlank()) { "Guardrail name must not be blank." }
    }

    private val perCallKey = "inputGuardrail:" + UUID.randomUUID()

    override suspend fun beforeAgent(state: AgentState, context: C): AgentState {
        val input = state.messages.lastOrNull { it is Message.User } as? Message.User
        if (input == null) {
            currentCoroutineContext()[KaitRun]?.attributes?.put(perCallKey, ConcurrentHashMap.newKeySet<String>())
            return state
        }
        verify(input.text, context)
        return state
    }

    override suspend fun beforeModel(state: AgentState, context: C): AgentState {
        @Suppress("UNCHECKED_CAST")
        val checked = currentCoroutineContext()[KaitRun]?.attributes?.get(perCallKey) as? MutableSet<String>
            ?: return state
        val input = state.messages.lastOrNull { it is Message.User } as? Message.User ?: return state
        if (input.text in checked) return state
        verify(input.text, context)
        checked += input.text
        return state
    }

    private suspend fun verify(text: String, context: C) {
        val result = check(text, context)
        if (result is GuardrailResult.Tripwire) {
            throw GuardrailTripwireException(name, GuardrailStage.Input, result.reason)
        }
    }
}

internal class OutputGuardrailMiddleware<C>(
    private val name: String,
    private val check: suspend (String, C) -> GuardrailResult,
) : AgentMiddleware<C> {
    override val runsAfterAgent: Boolean = false

    init {
        require(name.isNotBlank()) { "Guardrail name must not be blank." }
    }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: C,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        val response = handler(request)
        if (response.message.toolCalls.isNotEmpty()) return response
        val result = check(response.message.text, context)
        if (result is GuardrailResult.Tripwire) {
            throw GuardrailTripwireException(name, GuardrailStage.Output, result.reason)
        }
        return response
    }
}
