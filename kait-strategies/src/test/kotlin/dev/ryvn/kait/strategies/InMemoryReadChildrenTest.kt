@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore

class InMemoryReadChildrenTest : ReadChildrenCases() {
    private val store = InMemoryExecutionStore()

    override fun openStore(): ExecutionStore = store
}
