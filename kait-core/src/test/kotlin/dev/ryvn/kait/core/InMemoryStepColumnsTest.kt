@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.records.StepColumnsContract

class InMemoryStepColumnsTest : StepColumnsContract() {
    private var store = InMemoryExecutionStore()

    override fun columnStore(): ExecutionStore {
        store = InMemoryExecutionStore()
        return store
    }

    override fun stepColumns(runId: String): Map<String, List<String?>> =
        store.stepColumns(runId).entries.associate { (step, kept) -> step.id to listOf(kept.tool, kept.idempotencyKey, kept.outcome) }

    override fun stepOutputs(runId: String): Map<String, String?> = store.stepOutputs(runId).entries.associate { (step, output) -> step.id to output }
}
