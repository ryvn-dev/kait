@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.errors

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.core.toolWrites

internal suspend fun refundOrAsk(agent: SimpleAgent): String {
    // region every-write
    val result = agent.invoke("Refund order 7")
    val answer = if (result.allWritesCompleted) {
        "Refunded."
    } else {
        "Not sure: " + result.toolCalls.filter { it.writes }.joinToString { "${it.toolName} ${it.outcome}" }
    }
    // endregion
    return answer
}

internal suspend fun whatHappenedTo(store: ExecutionStore, key: String): List<ToolCallOutcome> {
    // region by-key
    val outcomes = store.listRuns(limit = 10, idempotencyKey = key).flatMap { run ->
        store.loadRun(run.runId)?.toolWrites().orEmpty().filter { it.idempotencyKey == key }.map { it.outcome }
    }
    // endregion
    return outcomes
}
