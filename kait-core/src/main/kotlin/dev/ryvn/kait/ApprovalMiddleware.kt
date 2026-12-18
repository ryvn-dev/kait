package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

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
    private val onDeny: ApprovalDenyBehavior,
    decide: suspend (ToolCallRequest, C) -> ApprovalDecision,
) : AgentMiddleware<C> {
    override val toolPolicy: ToolPolicy<C> = ToolPolicy(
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

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        val gated = currentCoroutineContext()[PolicyGate]?.policies
            ?.any { it.decide === toolPolicy.decide } == true
        if (gated) return handler(request)
        val decision = toolPolicy.decide(request, context)
        if (decision !is PolicyDecision.Deny) return handler(request)
        if (onDeny == ApprovalDenyBehavior.THROW) throw ToolDeniedException(request.name, decision.reason)
        return ToolResult(
            request.call.id,
            "Error: tool call denied: ${decision.reason}",
            isError = true,
            outcome = ToolCallOutcome.Rejected,
        )
    }
}

internal class PolicyGate(
    val policies: List<ToolPolicy<*>>,
) : AbstractCoroutineContextElement(PolicyGate) {
    companion object Key : CoroutineContext.Key<PolicyGate>
}

internal fun <C> List<AgentMiddleware<C>>.approvalPolicies(
    declared: List<ToolPolicy<C>>,
): List<ToolPolicy<C>> {
    val taken = declared.mapTo(mutableSetOf()) { it.name }
    var ordinal = 0
    return mapNotNull { it.toolPolicy }.map { policy ->
        var name: String
        do {
            ordinal++
            name = if (ordinal == 1) policy.name else "${policy.name}#$ordinal"
        } while (!taken.add(name))
        ToolPolicy(name, policy.decide, policy.onDeny)
    }
}
