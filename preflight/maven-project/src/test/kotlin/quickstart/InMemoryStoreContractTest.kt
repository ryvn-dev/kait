package quickstart

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.ExecutionStoreContract
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock

@OptIn(ExperimentalKaitApi::class)
class InMemoryStoreContractTest : ExecutionStoreContract() {
    override fun createStore(clock: Clock): ExecutionStore = InMemoryExecutionStore(clock = clock)

    @Test
    fun aStoreAuthorAddsOwnCasesNextToTheContract() {
        assertEquals(1_000, InMemoryExecutionStore().maxRuns)
    }
}
