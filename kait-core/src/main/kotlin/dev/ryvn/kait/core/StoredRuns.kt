package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoredRun

/**
 * Experimental: what an operator does with the runs of [store], for Java and for other code that blocks: find the writes whose
 * outcome is not known, settle them, and read runs. From Kotlin, call the suspending functions of the same names.
 *
 * ```java
 * var runs = new StoredRuns(store);
 * for (OpenWrite open : runs.openWrites()) System.out.println(open.getRunId() + " " + open.getUnknown().getKey());
 * runs.reconcileCompleted("refund-42", new StepKey("refund", 1), "receipt 7", "ann", "On the bank's list of today.");
 * ```
 *
 * It covers every write in the store: those of agents, durable steps, and those of [RecordedWrites].
 *
 * Each call blocks its thread until it ended. The calls that can be refused declare [ExecutionConflictException] (KAIT-E126),
 * whose `getReason()` says why. Kait's other errors and those of the store's database are not declared: catch [Exception] for
 * them.
 */
@ExperimentalKaitApi
public class StoredRuns(private val store: ExecutionStore) {
    /** Experimental: the first 100 writes that were started and have no recorded end, the oldest first. */
    @Throws(InterruptedException::class)
    public fun openWrites(): List<OpenWrite> = waiting { store.openWrites() }

    /**
     * Experimental: at most [limit] writes that were started and have no recorded end, the oldest first, after [after] when it
     * is not null: pass the last one of a page to get the next. Each call reads every run that is not finished.
     */
    @Throws(InterruptedException::class)
    public fun openWrites(limit: Int, after: OpenWrite?): List<OpenWrite> = waiting { store.openWrites(limit, after) }

    /**
     * Experimental: records that the write [step] of run [runId] was done, with the answer [result]: the next call gets it and
     * does not write. Call it only with what the other system confirms for the write's key.
     *
     * The answer is a string, as for [RecordedWrites] and for a tool. A durable step of Kotlin code with another result type
     * cannot read it: settle that one from Kotlin. [by] and [note] say who settled it and what they saw, and may be null; they
     * are stored as given, so put no secret there. A step that ended already is refused, and its first answer stays.
     */
    @Throws(ExecutionConflictException::class, InterruptedException::class)
    public fun reconcileCompleted(runId: String, step: StepKey, result: String, by: String?, note: String?): Unit =
        waiting { store.reconcileCompleted(runId, step, result, by, note) }

    /**
     * Experimental: records that the write [step] of run [runId] did not happen, for [reason], which the caller or a model may
     * read. The next call of a [RecordedWrites] write makes it again, so record this only when the request can no longer arrive.
     *
     * [by] and [note] are as for [reconcileCompleted], and so is what is refused. A write that its worker may still be making is
     * refused too, until the exception's `getLeaseUntil()`.
     */
    @Throws(ExecutionConflictException::class, InterruptedException::class)
    public fun reconcileFailed(runId: String, step: StepKey, reason: String, by: String?, note: String?): Unit =
        waiting { store.reconcileFailed(runId, step, reason, by, note) }

    /**
     * Experimental: who settled [step] of run [runId], with their note and the time. Null when nobody did or whoever did gave
     * neither, and when the store has no such run or step.
     */
    @Throws(InterruptedException::class)
    public fun settledBy(runId: String, step: StepKey): SettledBy? = waiting { store.loadRun(runId)?.stepRecord(step)?.settledBy }

    /**
     * Experimental: run [runId] with its steps and approvals, or null when the store does not have it. What a step holds, such as
     * its result, is JSON in Kait's own form; `toString()` of it is the JSON text.
     */
    @Throws(InterruptedException::class)
    public fun loadRun(runId: String): StoredRun? = waiting { store.loadRun(runId) }

    /**
     * Experimental: what happened in run [runId] and what to do next, as the JSON text of [RunRecords.runRecord]. A store that
     * keeps no such records throws [UnsupportedOperationException]; the in-memory and the JDBC store keep them.
     */
    @Throws(ExecutionConflictException::class, InterruptedException::class)
    public fun runRecord(runId: String): String {
        val records = store as? RunRecords ?: throw UnsupportedOperationException(
            "${store.javaClass.name} does not implement RunRecords, so there is no record of run '$runId'. A store that wraps " +
                "another one has to implement it and forward the calls.",
        )
        return waiting { records.runRecord(runId).toString() }
    }

    /** Experimental: at most [limit] runs, finished ones included, ordered by run id. */
    @Throws(InterruptedException::class)
    public fun listRuns(limit: Int): List<RunSnapshot> = listRuns(limit, null, null, null)

    /**
     * Experimental: at most [limit] runs, ordered by run id. Each of the others may be null: after the run [afterRunId], the last
     * of the page before; only runs with [status]; only runs that started a write of a tool under [idempotencyKey].
     */
    @Throws(InterruptedException::class)
    public fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
        waiting { store.listRuns(limit, afterRunId, status, idempotencyKey) }
}
