@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.decide
import dev.ryvn.kait.resume
import dev.ryvn.kait.start

suspend fun startDecideResume(agent: Agent<Staff>, staff: Staff): String {
    // region turn-shape
    val owner = TurnOwner(principal = staff.user, tenant = "acme") // from your authenticated session
    var turn = agent.start("Book the Grand for two nights", context = staff, runId = "order-42", owner = owner)
    if (turn is Turn.AwaitingApproval) {
        // A manager sees turn.approvals and decides, in this request or a later one:
        agent.decide("order-42", owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-ann"))
        // The turn goes on in this process or another one with the same execution store:
        turn = agent.resume("order-42", staff, owner)
    }
    val answer = (turn as Turn.Completed).result.text
    // endregion
    return answer
}
