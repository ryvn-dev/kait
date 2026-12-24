@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.LimitClaim
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRestriction
import kotlinx.coroutines.CancellationException
import java.time.Instant

internal sealed interface GateOutcome

/**
 * The gate let [request] through; [admission] is the tool's own, Admitted or, for a tool that needs a person,
 * NeedsApproval, and null for a call that goes on to a child run that has started all its work.
 */
internal class GateApproval(
    val request: ToolCallRequest,
    val admission: ToolAdmission?,
) : GateOutcome

internal class GateDenial(
    val exception: KaitException,
    val text: String = if (exception is ToolDeniedException) {
        "Error: tool call denied: ${exception.reason}"
    } else {
        "Error: ${exception.message}"
    },
) : GateOutcome {
    /** The run record's word for what refused the call; null when it has none, as for an idempotency key that is blank. */
    val reason: String? = when {
        exception is ToolDeniedException -> if (exception.restriction == null) "allow" else "restriction"
        exception is ToolException && exception.cause is IllegalArgumentException -> "arguments"
        else -> null
    }
}

/** KAIT-E135: tool [toolName] needs a person's approval and [path] cannot pause for one, so it did not run. */
internal fun approvalNeededError(toolName: String, path: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E135",
        "Tool '$toolName' needs a person's approval (declared with requireApproval), and $path cannot pause for " +
            "one, so it did not run. Run the turn with agent.start(message, context, runId, conversationId, owner), " +
            "which returns Turn.AwaitingApproval when it pauses, and continue it with agent.resume(runId, context, " +
            "owner, decisions), owner = TurnOwner(principal, tenant) from the authenticated session; in a run scope, " +
            "call the tool with callAfterApproval.",
    )

/**
 * How a `NeedsApproval` becomes runnable, and there is no other way: [withApproval], with an approval the runtime loaded
 * from its execution store, or [unasked], for a call its turn keeps as one the tool's `onlyWhen` needed no person for.
 * [claims] is what an admitted call counts toward its tool's limits, which whoever asks for it has to hold.
 */
internal class ApprovalAdmission(
    val withApproval: suspend (ToolAdmission.NeedsApproval, ApprovalRecord, Instant) -> ToolAdmission,
    val unasked: (ToolAdmission.NeedsApproval) -> ToolAdmission,
    val claims: (ToolAdmission) -> List<LimitClaim>,
)

/** The policy gate of one agent: a tool's own admission, then each of [restrictions] in order, and [approvals]. */
internal class ToolGate<C>(
    private val restrictions: List<ToolRestriction<C>>,
    private val approvals: ApprovalAdmission,
) {
    suspend fun enforcePolicyGate(
        request: ToolCallRequest,
        tool: Tool,
        context: C,
    ): GateOutcome {
        val admitted = tool.admit(request.arguments, context)
        val declaredKey = when (admitted) {
            is ToolAdmission.Denied -> return GateDenial(admitted.error)
            is ToolAdmission.Admitted -> admitted.declaredIdempotencyKey
            is ToolAdmission.NeedsApproval -> admitted.declaredIdempotencyKey
        }
        val gated = request.withDeclaredIdempotencyKey(declaredKey)
        restrictionDenial(gated, context)?.let { return GateDenial(it) }
        return GateApproval(gated, admitted)
    }

    /** The denial of the first of the agent's tool restrictions that denies [gated], or null when all allow it; one that throws denies. */
    suspend fun restrictionDenial(gated: ToolCallRequest, context: C): ToolDeniedException? {
        for (restriction in restrictions) {
            val decision = try {
                restriction.restrict(gated, context)
            } catch (e: Exception) {
                if (e is CancellationException && !cancelledInside(e)) throw e
                val reason = "restriction '${restriction.name}' failed; restrictions fail closed"
                return ToolDeniedException(gated.name, reason, restriction.name, e)
            }
            if (decision is ToolDecision.Deny) return ToolDeniedException(gated.name, decision.reason, restriction.name)
        }
        return null
    }

    /** What the call of [admission] counts toward its tool's limits; the caller holds it in the call's step. */
    fun claims(admission: ToolAdmission): List<LimitClaim> = approvals.claims(admission)

    /**
     * [admission], or for a tool that needs a person what the approval [held] admits at the store's time, or what an
     * [unasked] call is admitted as; KAIT-E135 with neither.
     */
    suspend fun admitWith(admission: ToolAdmission, held: HeldApproval?, unasked: Boolean, toolName: String): ToolAdmission = when {
        admission !is ToolAdmission.NeedsApproval -> admission
        unasked -> approvals.unasked(admission)
        else -> {
            val given = held ?: throw approvalNeededError(toolName, "this call")
            val now = given.now()
            val approval = given.approval
            if (!now.isBefore(approval.expiresAt)) {
                throw ExecutionConflictException(
                    approval.binding.runId, ExecutionConflictReason.ApprovalExpired, step = approval.binding.step,
                    approvalId = approval.approvalId,
                )
            }
            approvals.withApproval(admission, approval, now)
        }
    }
}
