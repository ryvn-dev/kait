@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.RunToolCall
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.core.RunStop
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishExpiredTurns
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.openFile
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.toolFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.time.Clock
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource
import kotlin.concurrent.withLock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * A [Worker] process whose application uses what 0.3.0-alpha.1 added: stops, limits over every run, files and read steps.
 * The same source is compiled against that release, the newest one and this build.
 */
object UpgradeWorker {
    /**
     * The name of a worker that stands still after every transaction of its store that wrote something: it answers with that
     * commit's number under "commit" and goes on after the next line it is sent.
     */
    const val EACH_COMMIT: String = "each-commit"

    @JvmStatic
    fun main(args: Array<String>) {
        val database = Database(JdbcDialect.valueOf(args[0]), System.getenv(Worker.URL_VARIABLE), args[1])
        val answers = System.out
        Worker.serve(
            args,
            desk = { store, conversations, outside, worker, stops ->
                UpgradeDesk(WholeStore(store, database.executions()), database, conversations, outside, worker, stops)
            },
            watch = { source, _ -> if (args[2] == EACH_COMMIT) standingStillAfterCommits(source, answers) else source },
        )
    }
}

private fun Database.executions(clock: Clock? = null) = JdbcExecutionStore(dataSource(), dialect, prefix, clock)

/** The worker's store with the two things its wrapper leaves out, which [own] does on the same tables. */
private class WholeStore(private val inner: RunLeases, private val own: JdbcExecutionStore) :
    RunRecords by (inner as RunRecords), RunLeases, RunStops, FileStoreProvider {
    override val fileStore: FileStore get() = own.fileStore

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = inner.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = inner.checkRunLease(runId)

    override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
        own.requestStop(runId, by, reason, resumable)

    override suspend fun stopRequest(runId: String): StopRequest? = own.stopRequest(runId)
}

/**
 * A [Desk] whose payments and notes count toward limits of an account, which runs with the same name before a '+' share. The
 * answer to the first of [Errand.Installments] is lost and a person is asked about the third. The note on "b" hands over a
 * file. In a run named [AT_WORK] a note ends once somebody asked the run to stop, and in one named [LOST] its answer is lost.
 */
internal class UpgradeDesk(
    store: RunLeases,
    private val database: Database,
    conversations: ConversationStore,
    outside: Outside,
    worker: String,
    stops: Stops,
) : Desk(store, conversations, outside, worker, stops) {

    override fun ToolsBuilder<String>.payTool() {
        writeTool<Price>(
            "pay", "Pay for an item",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { price, _ -> "pay:${price.run}:${price.item}" },
            approval = approvalOfPayments(),
            limits = listOf(limitTotal(max = PAID, key = { price, _ -> paidBy(price.run) }, amount = { price, _ -> price.amount.toLong() })),
        ) { price, _, key ->
            write("paid", price.run, price.item, key).also { if (price.isFirstInstallment) throw UnknownToolOutcomeException("pay", key) }
        }
    }

    override fun ToolsBuilder<String>.approvalOfPayments(): ToolApproval<Price, String> = requireApproval(
        principal = { _, principal -> principal },
        tenant = { _, _ -> TENANT },
        domainVersion = { price, _ -> "price@${price.amount}" },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = APPROVAL_LIFE,
        onlyWhen = { price, _ -> price.amount > SMALL || price.item == "c" },
    )

    override fun ToolsBuilder<String>.noteTool() {
        writeTool<Entry, ToolContent>(
            "note", "Write a note",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { entry, _ -> "note:${entry.run}:${entry.item}" },
            limits = listOf(limitTotal(max = NOTED, key = { entry, _ -> notedBy(entry.run) }, amount = { _, _ -> 1L })),
        ) { entry, _, key ->
            val noted = ToolContent(write("noted", entry.run, entry.item, key))
            if (AT_WORK in entry.run) awaitStop(entry.run)
            if (LOST in entry.run) throw UnknownToolOutcomeException("note", key)
            if (entry.item == "b") noted.withParts(listOf(toolFile(fileOf(entry.run).toByteArray(), name = "note.txt"))) else noted
        }
    }

    override suspend fun does(what: String, runId: String): JsonObject = when (what) {
        "stop" -> told(store.stopRun(runId, by = "ada"))
        "stopResumable" -> told(store.stopRun(runId, by = "ada", resumable = true))
        "runStop" -> told(checkNotNull(store.runStop(runId)))
        "paid" -> total(paidBy(runId))
        "noted" -> total(notedBy(runId))
        "finishExpired" -> finishExpired()
        "readFile" -> buildJsonObject { put("file", readFile(runId)) }
        "readStep", "durableStep" -> step(what, runId)
        "completeWithoutLease" -> done { store.reconcileCompleted(runId, openStep(runId), "found") }
        "failWithoutLease" -> done { store.reconcileFailed(runId, openStep(runId), "never arrived") }
        "finishWithoutLease" -> done { store.finishRun(runId, evenWithStartedSteps = true) }
        else -> super.does(what, runId)
    }

    private suspend fun done(block: suspend () -> Unit): JsonObject {
        block()
        return buildJsonObject { put("done", true) }
    }

    private suspend fun total(key: String): JsonObject = store.limitTotal(key).let { total ->
        buildJsonObject { put("used", total.used); put("held", total.held) }
    }

    private suspend fun openStep(runId: String): StepKey = store.loadRun(runId)!!.outcomeUnknown.single().step

    private suspend fun awaitStop(runId: String) = withTimeout(60.seconds) {
        while ((store as RunStops).stopRequest(runId) == null) delay(20.milliseconds)
    }

    private fun told(stop: RunStop): JsonObject = buildJsonObject {
        put("atRest", stop.stopped)
        put("seen", stop.request.seen)
        put("seenAtStep", stop.seenAtStep)
        put("completed", keysOf(stop.completedWrites))
        put("unknown", keysOf(stop.unknownWrites))
        put("notStarted", JsonArray(stop.notStarted.map { JsonPrimitive(it.toolName) }))
    }

    private fun keysOf(calls: List<RunToolCall>) = JsonArray(calls.map { JsonPrimitive(it.idempotencyKey) })

    /** Finishes the turns nobody answered, on a day after the last approval of any turn here ran out. */
    private suspend fun finishExpired(): JsonObject {
        val later = database.executions(Clock.offset(Clock.systemUTC(), (APPROVAL_LIFE + 1.days).toJavaDuration()))
        return buildJsonObject { put("finished", JsonArray(later.finishExpiredTurns(grace = 0.seconds).map(::JsonPrimitive))) }
    }

    private suspend fun readFile(runId: String): String? =
        agentFor(Errand.Notes).openFile(runId, PlainContent.sha256(fileOf(runId)), owner)?.use { String(it.readBytes()) }

    /** A step of the application's own in the run of a turn, and whether its block ran now. */
    private suspend fun step(what: String, runId: String): JsonObject {
        var ran = false
        val result = owning(runId) {
            createAgent { model = FakeModel(emptyList()) }.runScope(store, runId) {
                if (what == "readStep") {
                    readStep<String>("stock", 1, boundTo = "a") { ran = true; "3 of a left" }
                } else {
                    durableStep<String>("tidy", 1, boundTo = "a") { ran = true; "tidied" }
                }
            }
        }
        return buildJsonObject {
            put("result", result)
            put("ran", ran)
        }
    }

    /** Runs [block] under the lease of [runId] when its turn was started under one. */
    private suspend fun <T> owning(runId: String, block: suspend () -> T): T {
        val leased = (store.loadRun(runId)?.run?.state as? JsonObject)?.get("leased")?.jsonPrimitive?.booleanOrNull == true
        return if (leased) store.withRunLease(runId) { block() } else block()
    }

    private val Price.isFirstInstallment: Boolean get() = item == "a" && amount <= SMALL

    companion object {
        /** What an account may pay in all, unless a person lets it pay more: one payment of 900 leaves no room for a second. */
        const val PAID: Long = 1_000

        /** How many notes an account may write in all; nobody is asked about another one. */
        const val NOTED: Long = 2

        const val AT_WORK: String = "at-work"
        const val LOST: String = "lost"

        fun fileOf(runId: String): String = "the note of $runId"

        private fun paidBy(runId: String): String = "paid/${runId.substringBefore('+')}"

        private fun notedBy(runId: String): String = "noted/${runId.substringBefore('+')}"
    }
}

/** [source] for a worker named [UpgradeWorker.EACH_COMMIT]. Commits on several threads are told of one after the other. */
private fun standingStillAfterCommits(source: DataSource, answers: PrintStream): DataSource {
    var commits = 0
    val oneAtATime = ReentrantLock()
    fun watched(connection: Connection): Connection {
        var wrote = false
        return proxy(Connection::class.java, connection) { method, args, result ->
            if (method.name == "prepareStatement" && !(args[0] as String).startsWith("SELECT")) wrote = true
            if (method.name == "commit" && wrote) {
                wrote = false
                oneAtATime.withLock {
                    answers.println(buildJsonObject { put("commit", ++commits) })
                    answers.flush()
                    readln()
                }
            }
            result
        }
    }
    return proxy(DataSource::class.java, source) { _, _, result -> if (result is Connection) watched(result) else result }
}

/** [target] with [then] told of every call once it returned; its answer is the caller's. */
private fun <T : Any> proxy(type: Class<T>, target: T, then: (Method, Array<out Any?>, Any?) -> Any?): T = type.cast(
    Proxy.newProxyInstance(type.classLoader ?: ClassLoader.getSystemClassLoader(), arrayOf(type)) { _, method, args ->
        val passed = args.orEmpty()
        val result = try {
            method.invoke(target, *passed)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
        then(method, passed, result)
    },
)
