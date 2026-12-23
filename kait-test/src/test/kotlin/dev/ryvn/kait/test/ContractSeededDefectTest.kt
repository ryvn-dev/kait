package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.time.Clock
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFailsWith

@OptIn(ExperimentalKaitApi::class)
class ContractSeededDefectTest {

    private fun contractWith(store: (Clock) -> ExecutionStore): ExecutionStoreContract =
        object : ExecutionStoreContract() {
            override fun createStore(clock: Clock): ExecutionStore = store(clock)
        }

    private fun runCase(contract: ExecutionStoreContract, case: ExecutionStoreContract.() -> Unit) {
        contract.openStore()
        try {
            contract.case()
        } finally {
            contract.closeStore()
        }
    }

    @Test
    fun `contract fails a store that ignores the expected version`() {
        val contract = contractWith {
            val delegate = InMemoryExecutionStore(clock = it)
            object : ExecutionStore by delegate {
                override suspend fun saveRun(
                    runId: String,
                    status: RunStatus,
                    state: JsonElement,
                    expectedVersion: Long,
                ): Long {
                    val current = delegate.loadRun(runId)?.run?.version ?: 0L
                    return delegate.saveRun(runId, status, state, current)
                }
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract) { `stale run version conflicts and leaves the run unchanged`() }
        }
    }

    @Test
    fun `contract fails a store that loses a completed step`() {
        val contract = contractWith {
            val delegate = InMemoryExecutionStore(clock = it)
            object : ExecutionStore by delegate {
                override suspend fun completeStep(
                    runId: String,
                    step: StepKey,
                    result: JsonElement,
                    expectedVersion: Long,
                ): Long = expectedVersion + 1
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract) { `completing a started step records the result and keeps the intent`() }
        }
    }

    @Test
    fun `contract fails a store that loads approvals by id instead of in request order`() {
        val contract = contractWith {
            val delegate = InMemoryExecutionStore(clock = it)
            object : ExecutionStore by delegate {
                override suspend fun loadRun(runId: String): StoredRun? =
                    delegate.loadRun(runId)?.let { run -> run.withApprovals(run.approvals.sortedBy { approval -> approval.approvalId }) }
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract) { `approvals load in the order they were requested`() }
        }
    }

    @Test
    fun `contract fails a store that lets an expired approval be approved`() {
        val contract = contractWith {
            val delegate = InMemoryExecutionStore(clock = it)
            object : ExecutionStore by delegate {
                override suspend fun decideApproval(
                    runId: String,
                    approvalId: String,
                    approved: Boolean,
                    decidedBy: String,
                ) = delegate.loadApproval(runId, approvalId)
                    ?.withState(
                        if (approved) dev.ryvn.kait.ApprovalState.Approved
                        else dev.ryvn.kait.ApprovalState.Denied,
                    )
                    ?.withDecidedBy(decidedBy)
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract) { `approving after expiry fails and the approval stays expired`() }
        }
    }

    @Test
    fun `contract fails a store that overwrites a started step`() {
        val contract = contractWith {
            val delegate = InMemoryExecutionStore(clock = it)
            object : ExecutionStore by delegate {
                override suspend fun startStep(
                    runId: String,
                    step: StepKey,
                    intent: JsonElement,
                    expectedVersion: Long,
                ): Long = try {
                    delegate.startStep(runId, step, intent, expectedVersion)
                } catch (e: Exception) {
                    expectedVersion + 1
                }
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract) {
                `a step whose outcome is unknown is never started again, not even at the current version with the same intent`()
            }
        }
    }

    /** Keeps numbers as a database column that parses them does: the exponent and the last zero are gone. */
    private class RespellingStore(private val delegate: ExecutionStore) : ExecutionStore by delegate {
        private fun respelled(payload: JsonElement): JsonElement =
            Json.parseToJsonElement(payload.toString().replace("1E+2", "100").replace("19.90", "19.9"))

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
            delegate.saveRun(runId, status, respelled(state), expectedVersion)

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
            delegate.completeStep(runId, step, respelled(result), expectedVersion)
    }

    @Test
    fun `contract fails a store that respells the numbers of a payload`() {
        fun contract() = contractWith { RespellingStore(InMemoryExecutionStore(clock = it)) }

        assertFailsWith<AssertionError> {
            runCase(contract()) {
                `tool call arguments in a run's state and in a step's intent come back with every number spelled as written`()
            }
        }
        assertFailsWith<AssertionError> {
            runCase(contract()) { `a step's result comes back with every number spelled as written`() }
        }
    }

    @Test
    fun `contract passes the in-memory store it ships with`() {
        val contract = contractWith { InMemoryExecutionStore(clock = it) }
        runCase(contract) { `load of an unknown run returns null`() }
        runCase(contract) { `stale run version conflicts and leaves the run unchanged`() }
    }
}
