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
    outcome = RunOutcome.NeedsHuman,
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
    private val appliesTo: (ToolCallRequest) -> Boolean,
    private val onDeny: ApprovalDenyBehavior,
    private val decide: suspend (ToolCallRequest, C) -> ApprovalDecision,
) : AgentMiddleware<C> {
    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: C,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        if (!appliesTo(request)) return handler(request)
        return when (val decision = decide(request, context)) {
            ApprovalDecision.Allow -> handler(request)
            is ApprovalDecision.Deny -> when (onDeny) {
                ApprovalDenyBehavior.ERROR_RESULT -> ToolResult(
                    request.call.id,
                    "Error: tool call denied: ${decision.reason}",
                    isError = true,
                )
                ApprovalDenyBehavior.THROW -> throw ToolDeniedException(request.name, decision.reason)
            }
        }
    }
}
