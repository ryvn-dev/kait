@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore

class InMemoryTurnStepTest : TurnStepCases() {
    private val store = InMemoryExecutionStore(clock = clock)

    override fun openStore(): ExecutionStore = store
}
