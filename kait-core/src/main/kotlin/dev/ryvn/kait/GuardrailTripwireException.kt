package dev.ryvn.kait

public enum class GuardrailStage { Input, Output }

public class GuardrailTripwireException(
    public val guardrail: String,
    public val stage: GuardrailStage,
    public val reason: String,
) : KaitException(
    "Guardrail '$guardrail' blocked the ${stage.name.lowercase()}: $reason. " +
        "Change the ${stage.name.lowercase()} or adjust the '$guardrail' check if this is a false positive.",
    outcome = RunOutcome.PolicyRejected,
    code = "KAIT-E112",
)
