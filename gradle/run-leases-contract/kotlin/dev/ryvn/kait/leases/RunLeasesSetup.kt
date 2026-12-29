package dev.ryvn.kait.leases

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.StepKey
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.fail
import kotlin.time.TimeSource

/** The store a contract of run leases runs on and the internal seams its cases need; each store's test gives them. */
@OptIn(ExperimentalKaitApi::class)
interface LeasedStores {
    /**
     * A store over new, empty storage whose leases last [ttlMillis], renew every [renewMillis] and stop work after
     * [watchdogMillis] without renewal, which the worker measures on [workerTime].
     */
    fun leasedStore(
        ttlMillis: Long,
        renewMillis: Long,
        watchdogMillis: Long,
        workerTime: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    ): RunLeases

    /** Another store over the storage of the last [leasedStore], as a second worker would open, with the same timing. */
    fun secondStore(): RunLeases

    /** The number of the last lease of [runId], or null when the run has no lease row. */
    fun leaseEpoch(runId: String): Long?

    /** The nonce of the live lease of [runId], or null. */
    fun leaseNonce(runId: String): String?

    /** When the lease of [runId] ends on the store's time, in epoch milliseconds. */
    fun leaseEnd(runId: String): Long

    /** Ends the lease of [runId] on the store's side, as if its worker had been paused past its end. */
    fun expireLease(runId: String)

    fun dispose() {}
}

/** What the run lease contracts write into a run and how they read a refusal. */
@OptIn(ExperimentalKaitApi::class)
abstract class RunLeasesSetup : LeasedStores {
    @AfterEach
    fun disposeStores() = dispose()

    protected val state = JsonObject(emptyMap())

    protected fun intent(id: String) = buildJsonObject { put("step", id) }

    protected fun result(value: String) = buildJsonObject { put("v", 1); put("result", value) }

    protected val charge = StepKey("charge", 1)

    protected suspend fun conflict(block: suspend () -> Unit): ExecutionConflictException {
        try {
            block()
        } catch (e: ExecutionConflictException) {
            return e
        }
        fail<Unit>("expected KAIT-E126")
        error("unreachable")
    }

    protected fun ExecutionConflictException.leaseRefusal() {
        assertEquals(ExecutionConflictReason.StaleVersion, reason, message)
        assertNull(expectedVersion)
    }

    /** Waits until the end of [runId]'s lease moved three times: the worker then counts a renewal that it began after this call. */
    protected suspend fun awaitRenewals(runId: String) = withTimeout(25_000) {
        repeat(3) {
            val end = leaseEnd(runId)
            while (leaseEnd(runId) <= end) delay(20)
        }
    }
}
