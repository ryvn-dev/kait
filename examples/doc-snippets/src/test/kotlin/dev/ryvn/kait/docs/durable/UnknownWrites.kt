@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlin.test.assertEquals

suspend fun pay(agent: SimpleAgent, runId: String, owner: TurnOwner) {
    // region unknown-read
    try {
        agent.start("Pay order 7.", runId, owner = owner)
    } catch (e: ExecutionConflictException) {
        val unknown = e.unknown ?: throw e
        println("Not confirmed: ${unknown.key}, sent at ${unknown.since}, ${unknown.why}")
    }
    // endregion
}

suspend fun listOpen(store: ExecutionStore) {
    // region unknown-list
    for (open in store.openWrites()) {
        println("${open.unknown.since} ${open.toolName ?: open.step.id} ${open.unknown.key} of run ${open.runId}")
    }
    // endregion
}

suspend fun settleAsDone(agent: SimpleAgent, store: ExecutionStore, runId: String, step: StepKey, owner: TurnOwner) {
    // region unknown-settle
    store.reconcileCompleted(runId, step, "receipt 7", by = "ann@acme", note = "On the bank's list of today.")
    agent.resume(runId, owner) // the model reads "receipt 7" and the turn goes on
    // endregion
}

suspend fun settleAsNotDone(store: ExecutionStore, runId: String, step: StepKey) {
    // region unknown-settle-not-done
    store.reconcileFailed(runId, step, "The bank has no such payment.", by = "ann@acme")
    // endregion
}

fun assertTold(model: FakeModel) {
    // region unknown-told
    assertEquals(
        "Error: It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
            "Tell the user that it is not known whether it was done, and that it has to be checked. " +
            "Do not say that it was processed or started.",
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().last().text,
    )
    // endregion
}
