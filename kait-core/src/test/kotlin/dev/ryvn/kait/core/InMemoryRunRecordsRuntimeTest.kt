@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.records.RunRecordsRuntimeContract

class InMemoryRunRecordsRuntimeTest : RunRecordsRuntimeContract() {
    private var store = InMemoryExecutionStore()

    override fun runtimeStore(): RunRecords {
        store = InMemoryExecutionStore()
        return store
    }

    override fun reopenedStore(): RunRecords = store
}
