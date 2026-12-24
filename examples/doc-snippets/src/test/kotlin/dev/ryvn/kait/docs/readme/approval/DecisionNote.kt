@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.decide

suspend fun approveWithNote(agent: SimpleAgent, store: ExecutionStore, runId: String, owner: TurnOwner, approvalId: String) {
    // region decision-note
    agent.decide(runId, owner, ApprovalDecision.approve(approvalId, by = "manager-ann", note = "ticket 4711"))
    println(store.loadApproval(runId, approvalId)?.note)
    // endregion
}
