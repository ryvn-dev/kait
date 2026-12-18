package dev.ryvn.kait

public sealed interface GuardrailResult {
    public data object Pass : GuardrailResult

    public data class Tripwire(public val reason: String) : GuardrailResult
}

public enum class GuardrailStage { INPUT, OUTPUT }

public class GuardrailTripwireException(
    public val guardrail: String,
    public val stage: GuardrailStage,
    public val reason: String,
) : KaitException(
    "Guardrail '$guardrail' blocked the ${stage.name.lowercase()}: $reason. " +
        "Change the ${stage.name.lowercase()} or adjust the '$guardrail' check if this is a false positive.",
    outcome = RunOutcome.NeedsHuman,
    code = "KAIT-E112",
)

public fun <C> inputGuardrailMiddleware(
    name: String,
    check: suspend (String) -> GuardrailResult,
): AgentMiddleware<C> = InputGuardrailMiddleware(name) { text, _ -> check(text) }

public fun <C> inputGuardrailMiddleware(
    name: String,
    check: suspend (String, C) -> GuardrailResult,
): AgentMiddleware<C> = InputGuardrailMiddleware(name, check)

public fun <C> outputGuardrailMiddleware(
    name: String,
    check: suspend (String) -> GuardrailResult,
): AgentMiddleware<C> = OutputGuardrailMiddleware(name) { text, _ -> check(text) }

public fun <C> outputGuardrailMiddleware(
    name: String,
    check: suspend (String, C) -> GuardrailResult,
): AgentMiddleware<C> = OutputGuardrailMiddleware(name, check)

internal class InputGuardrailMiddleware<C>(
    private val name: String,
    private val check: suspend (String, C) -> GuardrailResult,
) : AgentMiddleware<C> {
    init {
        require(name.isNotBlank()) { "Guardrail name must not be blank." }
    }

    override suspend fun beforeAgent(state: AgentState, context: C): AgentState {
        val input = state.messages.lastOrNull { it is Message.User } as? Message.User ?: return state
        val result = check(input.text, context)
        if (result is GuardrailResult.Tripwire) {
            throw GuardrailTripwireException(name, GuardrailStage.INPUT, result.reason)
        }
        return state
    }
}

internal class OutputGuardrailMiddleware<C>(
    private val name: String,
    private val check: suspend (String, C) -> GuardrailResult,
) : AgentMiddleware<C> {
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
            throw GuardrailTripwireException(name, GuardrailStage.OUTPUT, result.reason)
        }
        return response
    }
}
