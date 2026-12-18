package dev.ryvn.kait

public sealed interface PolicyDecision {
    public data object Allow : PolicyDecision
    public data class Deny(public val reason: String) : PolicyDecision
    public data class AwaitApproval(public val reason: String) : PolicyDecision
}

public class ToolPolicy<C> internal constructor(
    public val name: String,
    internal val decide: suspend (ToolCallRequest, C) -> PolicyDecision,
    internal val onDeny: ApprovalDenyBehavior? = null,
) {
    public constructor(
        name: String,
        decide: suspend (ToolCallRequest, C) -> PolicyDecision,
    ) : this(name, decide, null)
}

public object PolicyEvaluator {
    public fun evaluate(decisions: List<PolicyDecision>): PolicyDecision {
        decisions.filterIsInstance<PolicyDecision.Deny>().firstOrNull()?.let { return it }
        decisions.filterIsInstance<PolicyDecision.AwaitApproval>()
            .firstOrNull()?.let { return it }
        return PolicyDecision.Allow
    }
}

public class PolicyRejectedException(
    public val toolName: String,
    public val reason: String,
) : KaitException(
    "KAIT-E115: Policy rejected tool '$toolName': $reason. " +
        "The tool was not executed; change the request or the policy, " +
        "do not retry unchanged.",
    outcome = RunOutcome.PolicyRejected,
    code = "KAIT-E115",
)

public class AwaitingApprovalException(
    public val toolName: String,
    public val reason: String,
) : KaitException(
    "KAIT-E116: Tool '$toolName' is awaiting approval: $reason. " +
        "The tool was not executed; obtain approval, then retry.",
    outcome = RunOutcome.AwaitingApproval,
    code = "KAIT-E116",
)
