package dev.ryvn.kait

public sealed interface ApprovalDecision {
    public data object Allow : ApprovalDecision

    public data class Deny(public val reason: String) : ApprovalDecision
}

public enum class ApprovalDenyBehavior { ERROR_RESULT, THROW }

public class ToolDeniedException(
    public val toolName: String,
    public val reason: String,
) : KaitException(
    "Tool '$toolName' was denied: $reason. Change the approval rule, or pass " +
        "onDeny = ApprovalDenyBehavior.ERROR_RESULT to let the model see the denial and continue.",
    outcome = RunOutcome.PolicyRejected,
    code = "KAIT-E114",
)

public fun <C> approvalMiddleware(
    appliesTo: (ToolCallRequest) -> Boolean = { true },
    onDeny: ApprovalDenyBehavior = ApprovalDenyBehavior.ERROR_RESULT,
    decide: suspend (ToolCallRequest) -> ApprovalDecision,
): AgentMiddleware<C> = ApprovalMiddleware(appliesTo, onDeny) { request, _ -> decide(request) }

public fun <C> approvalMiddleware(
    appliesTo: (ToolCallRequest) -> Boolean = { true },
    onDeny: ApprovalDenyBehavior = ApprovalDenyBehavior.ERROR_RESULT,
    decide: suspend (ToolCallRequest, C) -> ApprovalDecision,
): AgentMiddleware<C> = ApprovalMiddleware(appliesTo, onDeny, decide)

internal class ApprovalMiddleware<C>(
    appliesTo: (ToolCallRequest) -> Boolean,
    onDeny: ApprovalDenyBehavior,
    decide: suspend (ToolCallRequest, C) -> ApprovalDecision,
) : AgentMiddleware<C> {
    val policy: ToolPolicy<C> = ToolPolicy(
        name = "approval",
        decide = { request, context ->
            if (!appliesTo(request)) {
                PolicyDecision.Allow
            } else {
                when (val decision = decide(request, context)) {
                    ApprovalDecision.Allow -> PolicyDecision.Allow
                    is ApprovalDecision.Deny -> PolicyDecision.Deny(decision.reason)
                }
            }
        },
        onDeny = onDeny,
    )
}

internal fun <C> List<AgentMiddleware<C>>.approvalPolicies(
    declared: List<ToolPolicy<C>>,
): List<ToolPolicy<C>> {
    val taken = declared.mapTo(mutableSetOf()) { it.name }
    var ordinal = 0
    return filterIsInstance<ApprovalMiddleware<C>>().map { middleware ->
        var name: String
        do {
            ordinal++
            name = if (ordinal == 1) middleware.policy.name else "${middleware.policy.name}#$ordinal"
        } while (!taken.add(name))
        ToolPolicy(name, middleware.policy.decide, middleware.policy.onDeny)
    }
}
