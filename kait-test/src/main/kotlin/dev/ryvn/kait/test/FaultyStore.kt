@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.StoredRun
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

/** A change of a run that an [ExecutionStore] is asked to store, where a [FaultyStore] can fail or stop. */
@ExperimentalKaitApi
public enum class StorePoint {
    /**
     * A save of a run that does not finish it: `saveRun` as `Running` or `Waiting`. A turn is saved when it starts,
     * before each model call, once the tool calls of a reply are known, when it pauses, and when a call that waited for
     * a person begins.
     */
    RunSave,

    /** The save that finishes a run: `saveRun` as `Finished`. */
    RunFinish,

    /** The start of a step, `startStep`: stored before a write tool's handler runs. */
    StepStart,

    /** The end of a step, `completeStep` or `failStep`: stored after a write tool's handler returned. */
    StepEnd,

    /** A request for a person's approval, `requestApproval`. */
    ApprovalRequest,

    /** A person's decision, `decideApproval` or `approveWithArguments`. */
    ApprovalDecision,

    /** An event of the run's record, `appendRunEvent`; only for a store that implements [RunRecords]. */
    RunEvent,
}

/**
 * The process of a [FaultyStore] stopped here. It is a [VirtualMachineError] so that nothing handles it as a failure of
 * the store or of a tool: Kait passes such an error on at once, without a retry, a tool result or an `afterAgent` hook,
 * and `catch (e: Exception)` does not see it. Expect it with `assertFailsWith<ProcessStopped> { agent.start(...) }`.
 */
@ExperimentalKaitApi
public class ProcessStopped internal constructor(message: String) : VirtualMachineError(message)

/**
 * An [ExecutionStore] that keeps everything in the store it wraps and fails, or stops the process, where a test asks:
 *
 * ```
 * val store = FaultyStore(InMemoryExecutionStore(clock = clock))
 * store.stopAt(StorePoint.StepEnd)
 * assertFailsWith<ProcessStopped> { agent(store).start("Book a room", runId = "r1") }
 * store.restart { reopened -> agent(reopened).resume("r1", owner = null) }
 * ```
 *
 * Make one with the function `FaultyStore(store)`. It implements [RunLeases], [RunRecords] and [RunStops] exactly when the
 * wrapped store does; a request to stop is no [StorePoint]. Ask for faults before the run or while it goes on; each is
 * counted from the moment it is asked for.
 * Faults due at the same change take turns in the order they were asked for, before those that apply to every one. Safe
 * for concurrent calls.
 *
 * **The stop it simulates.** [stopAt] and [stopAfter] end the process as its store sees it: from that change on, no
 * call through this object reaches the wrapped store, reads included, and each one throws [ProcessStopped], in every
 * coroutine that uses it. What the store took before stays.
 *
 * **What one JVM cannot show.** The stopped code still unwinds, so its `finally` blocks and its handlers for any
 * `Throwable` run, and what they send to other systems arrives; a killed process runs none of them. Code beside the
 * run goes on until its own next store call, and threads, static state and open connections survive. A run lease
 * ([RunLeases]) is given back as the call unwinds, where after a kill it runs out. A stop is before or after a change,
 * never in the middle of the store's own commit. Keep one test that kills a real process for those.
 */
@ExperimentalKaitApi
public sealed class FaultyStore : ExecutionStore {
    internal abstract val store: ExecutionStore

    private val lock = Any()
    private val faults = mutableListOf<Fault>()
    private val asked = mutableListOf<StoreChange>()

    @Volatile
    private var stop: String? = null

    /** The changes the run asked for so far, in order, refused and failed ones included. */
    public val points: List<StorePoint>
        get() = changes.map { it.point }

    /** True once the process of this store stopped, by [stopAt], [stopAfter] or [restart]. */
    public val stopped: Boolean
        get() = stop != null

    internal val changes: List<StoreChange>
        get() = synchronized(lock) { asked.toList() }

    /** Told of every change through this store, and asked for a fault where none was asked for here; see [verifyWrites]. */
    @Volatile
    internal var watch: StoreWatch? = null

    /**
     * The [nth] change at [point] from now, the next one by default, is refused as if another process had moved the run
     * on: it throws `ExecutionConflictException` (KAIT-E126, `StaleVersion`) and nothing is stored.
     */
    public fun refuse(point: StorePoint, nth: Int = 1): Unit = add(point, nth, Effect.Refuse)

    /** Every change at [point] from now on is refused, as [refuse] refuses one. */
    public fun refuseEvery(point: StorePoint): Unit = add(point, 1, Effect.Refuse, every = true)

    /**
     * The [nth] change at [point] from now, the next one by default, throws [error] and nothing is stored. The default
     * [error] is a [StoreConnectionException] (KAIT-E143), which says the change may be stored or not. Kait makes a
     * [StorePoint.StepEnd] or [StorePoint.RunEvent] that fails with that exception three times in all, so a run does not
     * notice one such failure there: use [failEvery].
     */
    public fun fail(point: StorePoint, nth: Int = 1, error: Throwable? = null): Unit = add(point, nth, Effect.Fail(error))

    /** Every change at [point] from now on fails, as [fail] fails one. */
    public fun failEvery(point: StorePoint, error: Throwable? = null): Unit = add(point, 1, Effect.Fail(error), every = true)

    /**
     * The [nth] change at [point] from now, the next one by default, is stored and then throws
     * [StoreConnectionException] (KAIT-E143), as when the connection drops before the store's answer comes.
     */
    public fun loseAnswer(point: StorePoint, nth: Int = 1): Unit = add(point, nth, Effect.LoseAnswer)

    /**
     * The process stops at the [nth] change at [point] from now, the next one by default, just before it is stored. At
     * [StorePoint.StepEnd] that is a write that took effect and whose end was never recorded.
     */
    public fun stopAt(point: StorePoint, nth: Int = 1): Unit = add(point, nth, Effect.StopBefore)

    /**
     * The process stops right after the [nth] change at [point] from now, the next one by default, was stored. At
     * [StorePoint.StepStart] that is a write recorded as started whose handler never ran.
     */
    public fun stopAfter(point: StorePoint, nth: Int = 1): Unit = add(point, nth, Effect.StopAfter)

    /**
     * Runs [block] as a new process would run: with a store that holds what the wrapped store holds and has none of
     * this one's faults. Build a new agent on that store and resume the run. This object stops when it has not yet, so
     * the old process cannot store anything beside the new one.
     *
     * A write the old process left started is refused as `StepRunning` until its lease ends on the store's clock, the
     * agent's run timeout plus 30 seconds by default, and as `StepOutcomeUnknown` after: move the clock on before the
     * restart to see the second. `CrashTest.atEveryPoint` does that, and restarts at every point of a run.
     */
    public suspend fun <T> restart(block: suspend (store: FaultyStore) -> T): T {
        synchronized(lock) { if (stop == null) stop = "The process of this FaultyStore ended when restart { } was called" }
        return block(FaultyStore(store))
    }

    /**
     * Throws AssertionError when a fault that was asked for never happened, because the run made no such change: the
     * test then shows nothing about it.
     */
    public fun assertEveryFaultFired() {
        val left = synchronized(lock) { faults.filter { !it.fired } }
        if (left.isNotEmpty()) {
            throw AssertionError(
                "These faults never happened: ${left.joinToString()}. The run asked its store for these changes, in order: " +
                    "$points. Build the agent with this store, and ask for the fault before the run gets to it.",
            )
        }
    }

    /** Applies [effect] to the [nth] change from now that is no [StorePoint.RunEvent]. */
    internal fun addAtChange(nth: Int, effect: Effect): Unit = add(null, nth, effect)

    private fun add(point: StorePoint?, nth: Int, effect: Effect, every: Boolean = false) {
        require(nth >= 1) { "nth is $nth. Pass 1 for the next change at this point, 2 for the one after it, and so on." }
        synchronized(lock) { faults += Fault(point, nth, effect, every) }
    }

    /** The fault due at [change]: one asked for once before one for every change; the others due wait for the next. */
    private fun dueAt(change: StoreChange): Fault? = synchronized(lock) {
        asked += change
        val here = faults.filter { if (it.point == null) change.point != StorePoint.RunEvent else it.point == change.point }
        val once = here.filter { !it.every && !it.fired }
        val due = once.firstOrNull { it.left == 1 } ?: here.firstOrNull { it.every }
        for (fault in once) if (fault.left > 1) fault.left--
        due?.also { it.fired = true }
    }

    private suspend fun <T> changing(
        point: StorePoint,
        runId: String,
        step: StepKey? = null,
        approvalId: String? = null,
        expectedVersion: Long? = null,
        detail: String? = null,
        until: Instant? = null,
        intent: JsonElement? = null,
        make: suspend () -> T,
    ): T {
        checkAlive()
        val change = StoreChange(point, runId, step, detail, until, intent)
        return when (val effect = dueAt(change)?.effect ?: watch?.due(change)) {
            null -> made(change, make).also { checkAlive() }
            Effect.Refuse -> throw ExecutionConflictException(
                runId, ExecutionConflictReason.StaleVersion, expectedVersion, step = step, approvalId = approvalId,
            )
            is Effect.Fail -> throw effect.error ?: connectionLost(change)
            Effect.LoseAnswer -> {
                made(change, make)
                throw connectionLost(change)
            }
            Effect.StopBefore -> stopNow("The process of this FaultyStore stopped before $change was stored")
            Effect.StopAfter -> {
                try {
                    made(change, make)
                } finally {
                    stop = "The process of this FaultyStore stopped after $change was stored"
                }
                stopNow(stop.orEmpty())
            }
        }
    }

    private suspend fun <T> made(change: StoreChange, make: suspend () -> T): T = make().also { watch?.stored(change) }

    internal suspend fun <T> reading(read: suspend () -> T): T {
        checkAlive()
        return read().also { checkAlive() }
    }

    internal suspend fun appending(runId: String, append: suspend () -> Unit): Unit =
        changing(StorePoint.RunEvent, runId, make = append)

    /** Stops the process here, as [stopAt] does at a change; [where] is the first half of the sentence it throws. */
    internal fun stopNow(where: String): Nothing {
        stop = where
        throw ProcessStopped(stoppedText(where))
    }

    internal fun checkAlive() {
        stop?.let { throw ProcessStopped(stoppedText(it)) }
    }

    private fun stoppedText(where: String): String =
        "$where, so no call through it reaches the store any more. Continue with restart { store -> ... } and build the " +
            "agent on the store its block gets; to look at what is stored, read the store this one wraps."

    private fun connectionLost(change: StoreChange): StoreConnectionException = StoreConnectionException(
        change.runId, change.step, "FaultyStore lost the connection at $change, as the test asked.", IOException("connection reset"),
    )

    override suspend fun loadRun(runId: String): StoredRun? = reading { store.loadRun(runId) }

    override suspend fun stepOutput(runId: String, step: StepKey): String? = reading { store.stepOutput(runId, step) }

    override suspend fun limitTotal(key: String): LimitTotal = reading { store.limitTotal(key) }

    override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal = reading { store.addToLimitTotal(key, amount) }

    override suspend fun listResumableRuns(limit: Int, afterRunId: String?): List<RunSnapshot> =
        reading { store.listResumableRuns(limit, afterRunId) }

    override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
        reading { store.listRuns(limit, afterRunId, status, idempotencyKey) }

    override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
        changing(if (status == RunStatus.Finished) StorePoint.RunFinish else StorePoint.RunSave, runId, expectedVersion = expectedVersion) {
            store.saveRun(runId, status, state, expectedVersion)
        }

    override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
        changing(StorePoint.StepStart, runId, step, expectedVersion = expectedVersion, until = leaseEnd(intent), intent = intent) {
            store.startStep(runId, step, intent, expectedVersion)
        }

    override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
        changing(StorePoint.StepEnd, runId, step, expectedVersion = expectedVersion, detail = "completed") {
            store.completeStep(runId, step, result, expectedVersion)
        }

    override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
        changing(StorePoint.StepEnd, runId, step, expectedVersion = expectedVersion, detail = "failed") {
            store.failStep(runId, step, error, expectedVersion)
        }

    override suspend fun requestApproval(
        runId: String,
        approvalId: String,
        binding: ApprovalBinding,
        expiresAt: Instant,
        expectedVersion: Long,
    ): Long = changing(StorePoint.ApprovalRequest, runId, binding.step, approvalId, expectedVersion, until = expiresAt) {
        store.requestApproval(runId, approvalId, binding, expiresAt, expectedVersion)
    }

    override suspend fun decideApproval(runId: String, approvalId: String, approved: Boolean, decidedBy: String): ApprovalRecord? =
        changing(StorePoint.ApprovalDecision, runId, approvalId = approvalId, detail = decisionWord(approved)) {
            store.decideApproval(runId, approvalId, approved, decidedBy)
        }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
    ): ApprovalRecord? = changing(StorePoint.ApprovalDecision, runId, approvalId = approvalId, detail = decisionWord(approved)) {
        store.decideApproval(runId, approvalId, approved, decidedBy, approvers)
    }

    override suspend fun approveWithArguments(runId: String, approvalId: String, arguments: JsonObject, decidedBy: String): ApprovalRecord? =
        changing(StorePoint.ApprovalDecision, runId, approvalId = approvalId, detail = decisionWord(true)) {
            store.approveWithArguments(runId, approvalId, arguments, decidedBy)
        }

    override suspend fun decideApproval(
        runId: String,
        approvalId: String,
        approved: Boolean,
        decidedBy: String,
        note: String,
        arguments: JsonObject?,
    ): ApprovalRecord? = changing(StorePoint.ApprovalDecision, runId, approvalId = approvalId, detail = decisionWord(approved)) {
        store.decideApproval(runId, approvalId, approved, decidedBy, note, arguments)
    }

    override suspend fun loadApproval(runId: String, approvalId: String): ApprovalRecord? = reading { store.loadApproval(runId, approvalId) }

    override suspend fun approvalReference(runId: String, approvalId: String): String? = reading { store.approvalReference(runId, approvalId) }

    override suspend fun approvalByReference(reference: String): ApprovalRecord? = reading { store.approvalByReference(reference) }

    override suspend fun listApprovals(
        limit: Int,
        after: ApprovalRecord?,
        runId: String?,
        tenant: String?,
        principal: String?,
        expiresBefore: Instant?,
    ): List<ApprovalRecord> = reading { store.listApprovals(limit, after, runId, tenant, principal, expiresBefore) }

    override suspend fun now(): Instant = reading { store.now() }

    /** What a [Fault] does to the change it is due at. */
    internal sealed interface Effect {
        object Refuse : Effect

        class Fail(val error: Throwable?) : Effect

        object LoseAnswer : Effect

        object StopBefore : Effect

        object StopAfter : Effect
    }

    private class Fault(val point: StorePoint?, var left: Int, val effect: Effect, val every: Boolean) {
        private val nth = left
        var fired = false

        override fun toString(): String {
            val name = when (effect) {
                Effect.Refuse -> "refuse"
                is Effect.Fail -> "fail"
                Effect.LoseAnswer -> "loseAnswer"
                Effect.StopBefore -> "stopAt"
                Effect.StopAfter -> "stopAfter"
            }
            return if (every) "${name}Every($point)" else "$name($point, nth = $nth)"
        }
    }
}

/**
 * Wraps [store] in a [FaultyStore]: a store that behaves as [store] until a test asks it to fail or to stop. It keeps
 * the run leases, run records and requests to stop of a [store] that has them.
 */
@ExperimentalKaitApi
public fun FaultyStore(store: ExecutionStore): FaultyStore = when {
    store is RunStops && store is RunLeases && store is RunRecords -> StoppableLeasedRecordedFaultyStore(store, store, store)
    store is RunStops && store is RunLeases -> StoppableLeasedFaultyStore(store, store)
    store is RunStops && store is RunRecords -> StoppableRecordedFaultyStore(store, store)
    store is RunStops -> StoppableFaultyStore(store)
    store is RunLeases && store is RunRecords -> LeasedRecordedFaultyStore(store, store)
    store is RunLeases -> LeasedFaultyStore(store)
    store is RunRecords -> RecordedFaultyStore(store)
    else -> PlainFaultyStore(store)
}

/**
 * One change a run asked its store for. [detail] says which of two a [StorePoint.StepEnd] or an approval's decision is;
 * [until] is the lease end a step's start records, or when an approval that is asked for expires; [intent] is what a step's start
 * records of the work.
 */
internal class StoreChange(
    val point: StorePoint,
    val runId: String,
    val step: StepKey?,
    val detail: String? = null,
    val until: Instant? = null,
    val intent: JsonElement? = null,
) {
    override fun toString(): String = "$point${step?.let { " of step '${it.id}'" }.orEmpty()} of run '$runId'"
}

/** What a search over whole runs sees of the changes through a [FaultyStore], and does to them. */
internal interface StoreWatch {
    /** What to do to [change] before it is made; null makes it. */
    fun due(change: StoreChange): FaultyStore.Effect?

    /** [change] was stored. */
    fun stored(change: StoreChange)
}

/**
 * The lease end in the [intent] of a step Kait started (docs/stores.md, "The approval lease"); null for any other. It is
 * read here because a search needs it from the start of the step on, to let the clock pass it and to time a late effect,
 * and nothing was thrown by then. Once Kait throws, `ExecutionConflictException.leaseUntil` says it.
 */
private fun leaseEnd(intent: JsonElement): Instant? =
    ((intent as? JsonObject)?.get("leaseUntil") as? JsonPrimitive)?.contentOrNull?.let {
        try {
            Instant.parse(it)
        } catch (other: DateTimeParseException) {
            null
        }
    }

private fun decisionWord(approved: Boolean): String = if (approved) "approved" else "rejected"

private class PlainFaultyStore(override val store: ExecutionStore) : FaultyStore()

private open class LeasedFaultyStore(override val store: RunLeases) : FaultyStore(), RunLeases {
    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = reading { store.withRunLease(runId, block) }

    override suspend fun checkRunLease(runId: String): Unit = reading { store.checkRunLease(runId) }
}

private open class RecordedFaultyStore(override val store: RunRecords) : FaultyStore(), RunRecords {
    override suspend fun runRecord(runId: String): JsonObject = reading { store.runRecord(runId) }

    override suspend fun runConfigurations(runId: String): List<JsonObject?> = reading { store.runConfigurations(runId) }

    override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject): Unit =
        appending(runId) { store.appendRunEvent(runId, eventId, event) }
}

private open class LeasedRecordedFaultyStore(store: RunLeases, private val records: RunRecords) : LeasedFaultyStore(store), RunRecords {
    override suspend fun runRecord(runId: String): JsonObject = reading { records.runRecord(runId) }

    override suspend fun runConfigurations(runId: String): List<JsonObject?> = reading { records.runConfigurations(runId) }

    override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject): Unit =
        appending(runId) { records.appendRunEvent(runId, eventId, event) }
}

private class StoppableFaultyStore(override val store: RunStops) : FaultyStore(), RunStops {
    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        reading { store.requestStop(runId, by, reason, resumable) }

    override suspend fun stopRequest(runId: String): StopRequest? = reading { store.stopRequest(runId) }
}

private class StoppableLeasedFaultyStore(store: RunLeases, private val stops: RunStops) : LeasedFaultyStore(store), RunStops {
    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        reading { stops.requestStop(runId, by, reason, resumable) }

    override suspend fun stopRequest(runId: String): StopRequest? = reading { stops.stopRequest(runId) }
}

private class StoppableRecordedFaultyStore(store: RunRecords, private val stops: RunStops) : RecordedFaultyStore(store), RunStops {
    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        reading { stops.requestStop(runId, by, reason, resumable) }

    override suspend fun stopRequest(runId: String): StopRequest? = reading { stops.stopRequest(runId) }
}

private class StoppableLeasedRecordedFaultyStore(store: RunLeases, records: RunRecords, private val stops: RunStops) :
    LeasedRecordedFaultyStore(store, records), RunStops {
    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        reading { stops.requestStop(runId, by, reason, resumable) }

    override suspend fun stopRequest(runId: String): StopRequest? = reading { stops.stopRequest(runId) }
}
