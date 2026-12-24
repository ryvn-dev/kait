@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.resume

suspend fun stopForGood(store: ExecutionStore, runId: String) {
    // region stop-run
    val stop = store.stopRun(runId, by = "ada", reason = "wrong customer")
    if (!stop.stopped) println("asked; the call that is running ends first")
    stop.completedWrites.forEach { println("done: ${it.toolName}") }
    stop.unknownWrites.forEach { println("ask the other system: ${it.toolName} ${it.idempotencyKey}") }
    stop.notStarted.forEach { println("never ran: ${it.toolName}") }
    // endregion
}

suspend fun askToRest(store: ExecutionStore, runId: String) {
    // region stop-resumable
    store.stopRun(runId, by = "ops", reason = "deploy", resumable = true)
    // endregion
}

suspend fun goOn(agent: SimpleAgent, runId: String, owner: TurnOwner): Turn {
    // region stop-resumed
    val turn = agent.resume(runId, owner)
    // endregion
    return turn
}
