package dev.ryvn.kait

/** Whether a guardrail checks input or output. */
public enum class GuardrailStage {
    /** The user message, checked before the first model call. */
    Input,

    /** The final answer, checked when the model's last response is complete. */
    Output,
}

/** A guardrail tripped and stopped the run (KAIT-E112). */
public class GuardrailTripwireException(
    /** Name of the guardrail that tripped. */
    public val guardrail: String,
    /** Stage at which the guardrail tripped. */
    public val stage: GuardrailStage,
    /** Human-readable reason naming the fix or the denial cause. */
    public val reason: String,
) : KaitException(
    "Guardrail '$guardrail' blocked the ${stage.name.lowercase()}: $reason. " +
        "Change the ${stage.name.lowercase()} or adjust the '$guardrail' check if this is a false positive.",
    outcome = RunOutcome.Rejected,
    code = "KAIT-E112",
)
