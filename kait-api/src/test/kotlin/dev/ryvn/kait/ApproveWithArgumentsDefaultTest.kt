package dev.ryvn.kait

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

@OptIn(ExperimentalKaitApi::class)
class ApproveWithArgumentsDefaultTest {
    @Test
    fun `a store that does not record changed arguments refuses with KAIT-E223 and decides nothing`() = runBlocking {
        val store = StoreWithoutChangedArguments()
        val failure = assertThrows<KaitConfigurationException> {
            store.approveWithArguments("run-7", "approval-3", JsonObject(emptyMap()), "person-1")
        }
        assertEquals("KAIT-E223", failure.code)
        assertEquals(
            "KAIT-E223: This execution store does not record an approval with changed arguments, so approval " +
                "'approval-3' of run 'run-7' was not decided. Use InMemoryExecutionStore or JdbcExecutionStore, " +
                "or implement approveWithArguments in your store.",
            failure.message,
        )
        assertEquals(0, store.writes)
    }
}

@OptIn(ExperimentalKaitApi::class)
private class StoreWithoutChangedArguments : ExecutionStore {
    /** How often the store was asked to write anything. */
    var writes = 0

    override suspend fun loadRun(runId: String): StoredRun? = null

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> = emptyList()

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        (expectedVersion + 1).also { writes++ }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        (expectedVersion + 1).also { writes++ }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        (expectedVersion + 1).also { writes++ }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        (expectedVersion + 1).also { writes++ }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long = (expectedVersion + 1).also { writes++ }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
    ): ApprovalRecord? = null.also { writes++ }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = null

    override suspend fun now(): Instant = Instant.EPOCH
}
