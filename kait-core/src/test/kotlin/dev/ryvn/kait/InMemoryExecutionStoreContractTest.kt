@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.ExecutionStoreContract
import java.time.Clock

class InMemoryExecutionStoreContractTest : ExecutionStoreContract() {
    override fun createStore(clock: Clock): ExecutionStore = InMemoryExecutionStore(clock = clock)
}
