package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import java.sql.Connection
import java.sql.SQLException

/**
 * Experimental: makes one change in the database this store is in, and records it in the same transaction, so that the change
 * is there exactly when its record is. A call that finds the record returns its stored answer, and [block] does not run.
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 *
 * ```
 * val outcome = store.transactionStep("refund-42", "refund", boundTo = "1900 cents") { connection ->
 *     connection.prepareStatement("INSERT INTO refunds (order_id, cents) VALUES ('42', 1900)").use { it.executeUpdate() }
 * }
 * ```
 *
 * Kait opens the transaction, gives its [Connection] to [block], and commits. For a transaction your own code or framework
 * opens and commits there is [transactionStepIn]. Your tables have to be in the database of the store.
 *
 * [runId], [id] and [boundTo] mean what they mean for `recordedWrite`: the run id is the id of the business operation, or the
 * idempotency key in the handler of a write tool, and the run holds this step alone. A call with ids that were used with other
 * content, or for other work, is [WriteOutcome.NotDone].
 *
 * [block] changes rows through the connection it gets, and nothing else: no commit, no close, no call to another system. It
 * runs again, up to five times in all, when the database aborts the transaction because of another one (PostgreSQL 40001 and
 * 40P01, SQLite BUSY and LOCKED), and what it did before is rolled back each time. Keep it short, since a second call of the
 * same step waits for it. What it does decides the outcome:
 * - it returns: its value is recorded, the run is finished, and this and every later call is [WriteOutcome.Done];
 * - it throws [ToolException]: everything is rolled back, and the call is [WriteOutcome.NotDone]. A later call runs it again;
 * - it throws anything else: everything is rolled back, and the exception is thrown.
 *
 * When the connection breaks while the transaction is committed, the call looks at the record and answers by it. It is
 * [WriteOutcome.Unknown] only when the database cannot be reached for that; a later call then knows. Without the tables of the
 * store in its database it throws KAIT-E257. Keep finished runs as long as the same request can come again
 * ([JdbcExecutionStore.deleteFinishedRuns]): once a run is gone, its change is made again.
 */
@ExperimentalKaitApi
public suspend inline fun <reified T> JdbcExecutionStore.transactionStep(
    runId: String,
    id: String,
    boundTo: String,
    noinline block: (Connection) -> T,
): WriteOutcome<T> = transactionStep(runId, id, boundTo, serializer<T>(), block)

/**
 * Experimental: [transactionStep] whose answer is recorded with [serializer].
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 */
@ExperimentalKaitApi
public suspend fun <T> JdbcExecutionStore.transactionStep(
    runId: String,
    id: String,
    boundTo: String,
    serializer: KSerializer<T>,
    block: (Connection) -> T,
): WriteOutcome<T> {
    requireIds("transactionStep", runId, id)
    val call = TransactionStepCall(this, runId, id, boundTo, serializer, block)
    if (leaseOf(this, runId) != null) return call.openAround()
    return withContext(dispatcher) { call.committed() }
}

/**
 * Experimental: [transactionStep] in a transaction you opened, on its [connection]. You commit it, and the change of [block] and
 * its record are stored by that commit or not at all.
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 *
 * ```
 * @Transactional(rollbackFor = [Exception::class])
 * fun refund(order: String, cents: Long): WriteOutcome<String> =
 *     store.transactionStepIn(DataSourceUtils.getConnection(dataSource), "refund-$order", "refund", boundTo = "$cents cents") {
 *         refunds.insert(order, cents) // through the same transaction
 *     }
 * ```
 *
 * Kait never commits, rolls back or repeats anything here, and keeps nothing in memory. So [WriteOutcome.Done] is true once you
 * committed, and every exception, of [block] or of Kait, asks you to roll back: a transaction that is committed after one can
 * leave the step started, which later calls answer with [WriteOutcome.Unknown]. When the database aborts the transaction
 * because of another one, KAIT-E143 says so; run the whole transaction again, as you would without Kait.
 *
 * When your own commit throws, the change may be stored all the same, so do not report a failure: open a new transaction and
 * make the same call again. [WriteOutcome.Done] with `repeated` true says that it was stored. With `repeated` false it was not,
 * and the new commit stores it.
 *
 * It throws KAIT-E257, and [block] does not run, for a connection in auto-commit mode or read-only, and for one to another
 * database than the store's or to one without the store's tables. A second call of the same step waits until the first
 * transaction ends, so keep it short.
 */
@ExperimentalKaitApi
public inline fun <reified T> JdbcExecutionStore.transactionStepIn(
    connection: Connection,
    runId: String,
    id: String,
    boundTo: String,
    noinline block: (Connection) -> T,
): WriteOutcome<T> = transactionStepIn(connection, runId, id, boundTo, serializer<T>(), block)

/**
 * Experimental: [transactionStepIn] whose answer is recorded with [serializer].
 * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
 */
@ExperimentalKaitApi
public fun <T> JdbcExecutionStore.transactionStepIn(
    connection: Connection,
    runId: String,
    id: String,
    boundTo: String,
    serializer: KSerializer<T>,
    block: (Connection) -> T,
): WriteOutcome<T> {
    requireIds("transactionStepIn", runId, id)
    val call = TransactionStepCall(this, runId, id, boundTo, serializer, block)
    if (leaseOnThread.get()?.find(this, runId) != null) return call.openAround()
    return try {
        requireOpenTransaction(connection)
        requireOwnTables(connection)
        call.on(connection)
    } catch (failed: BlockFailed) {
        throw failed.cause
    } catch (failure: SQLException) {
        if (isMissingTable(failure, dialect)) throw noTablesThere(failure)
        val aborted = if (transactions.isContention(failure)) "because of another transaction " else ""
        databaseFailed(
            runId, null,
            "${aborted}while step '$id' of run '$runId' was recorded in your transaction, of which nothing is stored. Roll it back " +
                "and run it again from its beginning.",
        )(failure)
    }
}

private fun requireIds(function: String, runId: String, id: String) {
    require(runId.isNotBlank()) {
        "$function got a blank runId. Pass the id of the business operation, such as \"refund-42\": a repeated request must bring " +
            "the same id, so that the change is found and not made again."
    }
    require(id.isNotBlank()) { "$function got a blank id. Name the work, such as \"refund\"; the name stands in the store and in logs." }
}

private fun requireOpenTransaction(connection: Connection) {
    if (connection.autoCommit) {
        throw KaitConfigurationException(
            "KAIT-E257",
            "The connection is in auto-commit mode, where each statement is a transaction of its own, so your change and its record " +
                "could not be one commit. Nothing ran. Pass the connection your transaction is on: in Spring that is " +
                "DataSourceUtils.getConnection(dataSource) in a @Transactional method, and not dataSource.getConnection(). With plain " +
                "JDBC set autoCommit to false before, and commit after. Or call transactionStep, which opens and commits a " +
                "transaction itself.",
        )
    }
    if (connection.isReadOnly) {
        throw KaitConfigurationException(
            "KAIT-E257",
            "The connection is read-only, so neither your change nor its record can be stored. Nothing ran. Pass the connection of a " +
                "transaction that may write: in Spring, take readOnly = true off the @Transactional around this call.",
        )
    }
}

/** What the block of a step threw, carried past the handling of the store's own failures. */
private class BlockFailed(override val cause: Throwable) : RuntimeException(null, cause, false, false)

/**
 * One call of [transactionStep] or [transactionStepIn]. The rows are those of a finished `recordedWrite`: its run, made and
 * finished here, and one durable step with its start, its end and its events.
 */
@OptIn(ExperimentalKaitApi::class)
private class TransactionStepCall<T>(
    private val store: JdbcExecutionStore,
    private val runId: String,
    private val id: String,
    boundTo: String,
    private val serializer: KSerializer<T>,
    private val block: (Connection) -> T,
) {
    private val bound = canonicalArgumentsHash(buildJsonObject { put("boundTo", boundTo) })

    private var step = StepKey(id, 1)

    /** True once everything is written and only the commit is left. */
    private var written = false

    /** True once the answer is read from the record of an earlier call, and the commit has nothing of this one. */
    private var onlyRead = false
    private var readAgain = false

    /** The failure that broke the connection during a commit, which may have been carried out. */
    private var lostCommit: SQLException? = null

    /** [on] in a transaction of the store. */
    suspend fun committed(): WriteOutcome<T> {
        while (true) {
            try {
                return store.transactions.run { connection ->
                    try {
                        on(connection)
                    } catch (failed: BlockFailed) {
                        throw abortedIn(failed) ?: failed
                    }
                }
            } catch (failed: BlockFailed) {
                val cause = failed.cause
                if (cause is ToolException) return notDone(cause.message.orEmpty(), bySelf = true)
                throw cause
            } catch (failure: SQLException) {
                val lost = lostCommit
                when {
                    lost != null -> return unknown(
                        step,
                        UnknownWhy.CheckFailed("The connection broke while the change was committed, and the store could not be asked: ${failure.message}"),
                    )
                    // Its locks end with it, so the next try waits for that commit and then sees whether it was carried out.
                    written && isConnectionLoss(failure) -> lostCommit = failure
                    onlyRead && !readAgain && isConnectionLoss(failure) -> readAgain = true
                    store.transactions.isContention(failure) -> store.contention(runId, null, failure)
                    isMissingTable(failure, store.dialect) -> throw store.noTablesThere(failure)
                    // The commit was refused, by a constraint that is checked last say.
                    written -> throw failure
                    else -> store.databaseFailed(runId, null, "while step '$id' of run '$runId' was made and recorded. Nothing of this call is stored.")(failure)
                }
            }
        }
    }

    /** The step on [connection], in a transaction that something else ends. */
    fun on(connection: Connection): WriteOutcome<T> {
        written = false
        onlyRead = false
        val run = store.LockedRun(connection, runId)
        val last = run.stored?.let { stored ->
            otherWork(stored)?.let { return refused(it) }
            stored.steps.maxByOrNull { it.step.version }
        }
        when (last) {
            is StepRecord.Completed -> return WriteOutcome.Done(answerOf(last), repeated = lostCommit == null).also { onlyRead = true }
            is StepRecord.Started -> return unknown(last.step, if (run.heldUntil == null) UnknownWhy.NoCheck else UnknownWhy.StillRunning, last, run)
            is StepRecord.Failed, null -> Unit
        }
        step = StepKey(id, (last?.step?.version ?: 0) + 1)
        if (run.stored?.run?.status == RunStatus.Finished) {
            return notDone("Run '$runId' is finished without this step being done, so it is not made under this id.", bySelf = false)
        }
        if (run.heldUntil != null) return unknown(step, UnknownWhy.StillRunning, null, run)
        run.start(step, buildJsonObject { put("step", id); put("version", step.version); put("boundTo", bound) })
        val value = try {
            block(connection)
        } catch (failure: Throwable) {
            throw BlockFailed(failure)
        }
        run.complete(step, buildJsonObject { put("v", 1); put("result", Json.encodeToJsonElement(serializer, value)) })
        written = true
        return WriteOutcome.Done(value, repeated = false)
    }

    /** What the database said when it aborted the transaction in the block, which a framework may have wrapped; else null. */
    private fun abortedIn(failed: BlockFailed): SQLException? =
        generateSequence(failed.cause) { it.cause }.take(MOST_CAUSES).filterIsInstance<SQLException>()
            .firstOrNull(store.transactions::isContention)

    /** What run [stored] was used for before, when that is not this step; null when it is. */
    private fun otherWork(stored: StoredRun): String? {
        val other = stored.steps.firstOrNull { it.step.id != id || it.intent.text("step") == null || it.intent.text("turn") != null }
        if (other != null || stored.approvals.isNotEmpty() || (stored.run.state as? JsonObject)?.isEmpty() != true) {
            val what = other?.let { "step '${it.step.id}'" } ?: "a turn of an agent"
            return "Run '$runId' already holds $what, and the run of a transaction step holds that step alone. Give step '$id' a run " +
                "id of its own, such as \"$runId-$id\"."
        }
        val earlier = stored.steps.firstOrNull { it.intent.text("boundTo") != bound } ?: return null
        return "Step '$id' of run '$runId' was made before with other content (recorded boundTo ${earlier.intent.text("boundTo")}, " +
            "this call $bound). A run id is one change on one content: for a new change pass a new run id, taken from the business " +
            "operation and not from a request or a tool call."
    }

    fun openAround(): WriteOutcome.NotDone = refused(
        "Run '$runId' is open around this call, and the run of a transaction step holds that step alone. Give it a run id of its " +
            "own, such as \"$runId-$id\", or the idempotency key in the handler of a tool.",
    )

    private fun refused(why: String) =
        WriteOutcome.NotDone("$why Nothing ran.", "This was not done. An earlier request with the same id was for something else.")

    private fun notDone(why: String, bySelf: Boolean): WriteOutcome.NotDone {
        val said = why.replace(codeInFront, "")
        return WriteOutcome.NotDone(said, if (bySelf) "This was not done: $said" else "This was not done.")
    }

    private fun unknown(step: StepKey, why: UnknownWhy, started: StepRecord.Started? = null, run: JdbcExecutionStore.LockedRun? = null) =
        WriteOutcome.Unknown(keyOf(step), why, started?.startedAt, run?.heldUntil, "It is not known whether this was done.")

    /** The idempotency key `recordedWrite` gives this step. */
    private fun keyOf(step: StepKey): String = "${part(runId)}:${part(step.id)}@${step.version}"

    private fun part(text: String): String = text.replace("%", "%25").replace(":", "%3A").replace("@", "%40")

    private fun answerOf(record: StepRecord.Completed): T {
        val fields = record.result as? JsonObject
        val result = fields?.get("result")?.takeIf { (fields["v"] as? JsonPrimitive)?.intOrNull == 1 }
        return try {
            Json.decodeFromJsonElement(serializer, requireNotNull(result) { "It is not {\"v\":1,\"result\":<value>}." })
        } catch (e: Exception) {
            throw KaitConfigurationException(
                "KAIT-E132",
                "Step '$id' version ${record.step.version} of run '$runId' has a recorded result that cannot be read as " +
                    "${serializer.descriptor.serialName}, so it was not returned and the step was not run again. Read it with the type " +
                    "it was recorded with.",
                e,
            )
        }
    }

    private fun JsonElement?.text(field: String): String? = ((this as? JsonObject)?.get(field) as? JsonPrimitive)?.contentOrNull

    private companion object {
        val codeInFront = Regex("^KAIT-E[0-9]{3}: ")

        /** A cause may lead back to itself. */
        const val MOST_CAUSES = 50
    }
}
