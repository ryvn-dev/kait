@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start

/** The turn that answers [message], or null while an earlier turn of the conversation still waits for a person. */
suspend fun nextMessage(
    agent: Agent<Staff>,
    staff: Staff,
    owner: TurnOwner,
    conversationId: String,
    waitingRun: String?,
    runId: String,
    message: String,
): Turn? {
    // region next-message
    // waitingRun is the run id your application kept when the conversation's last turn paused, or null.
    if (waitingRun != null) {
        if (agent.pendingApprovals(waitingRun, owner).isNotEmpty()) return null // tell the user what still waits
        // Every approval is decided or has expired: finish that turn first. It can pause again.
        if (agent.resume(waitingRun, staff, owner) is Turn.AwaitingApproval) return null
    }
    return agent.start(message, staff, runId, conversationId, owner)
    // endregion
}
