@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.decide
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.PrintStream
import java.time.Clock
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

/**
 * One process that works on a [Database]: it reads a command per line and answers each with one line of JSON. It uses
 * only the public API of the released version, so that the same source also compiles against this build.
 */
class Worker(
    private val database: Database,
    private val name: String,
    behind: Duration,
    private val answer: (JsonObject) -> Unit,
    desk: (RunLeases, ConversationStore, Outside, String, Stops) -> Desk = ::Desk,
    watch: (DataSource, Stops) -> DataSource = { source, _ -> source },
) : Commanded {
    @Volatile
    private var stop: String? = null

    private val stops = Stops({ stop }) { place -> answer(buildJsonObject { put("stopped", place) }) }
    private val outside = Outside(database)
    private val clock = if (behind.isZero) null else Clock.offset(Clock.systemUTC(), behind.negated())
    private val source = watch(database.dataSource(), stops)
    private val jdbcStore = JdbcExecutionStore(source, database.dialect, database.prefix, clock)
    private val jdbcConversations = database.conversations(source)
    private val store: RunLeases = StoppingStore(jdbcStore, stops)
    private val desk = desk(store, StoppingConversations(jdbcConversations, stops), outside, name, stops)

    override fun handle(command: JsonObject): JsonObject = runBlocking {
        stop = command["stop"]?.jsonPrimitive?.contentOrNull
        val runId = command["run"]?.jsonPrimitive?.content.orEmpty()
        try {
            when (val what = command.getValue("do").jsonPrimitive.content) {
                "createSchema" -> done { jdbcStore.createSchema(); jdbcConversations.createSchema() }
                "migrateSchema" -> done { jdbcStore.migrateSchema() }
                "createOutside" -> done { outside.create() }
                "start" -> errand(command).let { reply(desk.agentFor(it).start(it.message(runId), Desk.PRINCIPAL, runId, conversation(runId), desk.owner)) }
                "resume" -> reply(desk.agentFor(errand(command)).resume(runId, Desk.PRINCIPAL, desk.owner, *decisions(command)))
                "decide" -> buildJsonObject { put("pending", pending(desk.agentFor(errand(command)).decide(runId, desk.owner, *decisions(command)))) }
                "pending" -> buildJsonObject { put("pending", pending(desk.agentFor(errand(command)).pendingApprovals(runId, desk.owner))) }
                "scope" -> scope(runId)
                "finish" -> done {
                    val evenWithStartedSteps = command["evenWithStartedSteps"]?.jsonPrimitive?.booleanOrNull == true
                    underItsLease(runId) { store.finishRun(runId, evenWithStartedSteps) }
                }
                "reconcile" -> reconcile(runId, command.getValue("found").jsonPrimitive.contentOrNull)
                "deleteFinished" -> buildJsonObject { put("deleted", jdbcStore.deleteFinishedRuns(Instant.now().plusSeconds(CLOCK_SKEW_SECONDS), limit = 1000)) }
                "view" -> view(runId)
                "story" -> story(runId)
                else -> desk.does(what, runId)
            }
        } catch (failure: Exception) {
            failure.printStackTrace()
            refusal(failure)
        }
    }

    private suspend fun done(block: suspend () -> Unit): JsonObject {
        block()
        return buildJsonObject { put("done", true) }
    }

    private fun errand(command: JsonObject): Errand = Errand.valueOf(command.getValue("errand").jsonPrimitive.content)

    private fun conversation(runId: String): String = "conversation-$runId"

    private fun decisions(command: JsonObject): Array<ApprovalDecision> {
        fun ids(key: String) = command[key]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        return (ids("approve").map { ApprovalDecision.approve(it, by = "manager-bob") } +
            ids("reject").map { ApprovalDecision.reject(it, by = "manager-bob", message = "Too expensive.") }).toTypedArray()
    }

    private fun reply(turn: Turn): JsonObject = when (turn) {
        is Turn.Completed -> buildJsonObject {
            put("turn", "completed")
            put("text", turn.result.text)
            put("attempts", turn.result.providerAttempts)
            put("inputTokens", turn.result.usage.inputTokens)
        }
        is Turn.AwaitingApproval -> buildJsonObject {
            put("turn", "waiting")
            put("pending", pending(turn.approvals))
        }
        // An ending the released version does not have, such as a stop, named without its type.
        else -> buildJsonObject { put("turn", turn::class.simpleName) }
    }

    private fun pending(approvals: List<PendingApproval>): JsonArray = JsonArray(
        approvals.map {
            buildJsonObject {
                put("approvalId", it.approvalId)
                put("toolCallId", it.toolCallId)
                put("arguments", it.arguments)
                put("expiresAt", it.expiresAt.toString())
                put("reference", it.reference)
            }
        },
    )

    private fun refusal(failure: Exception): JsonObject = buildJsonObject {
        put("refused", (failure as? KaitException)?.code ?: failure::class.java.name)
        if (failure is ExecutionConflictException) {
            put("reason", failure.reason.name)
            put("step", failure.step?.id)
        }
    }

    /** A run scope with one step, done by the caller's own code and not by a turn. */
    private suspend fun scope(runId: String): JsonObject {
        val agent = createAgent { model = FakeModel(emptyList()) }
        val text = agent.runScope(store, runId) {
            durableStep<String>("reserve", 1, boundTo = "a") {
                stops.pass("before a")
                outside.arrive(runId, name, "reserve:$runId:a")
                stops.pass("after a")
                "reserved a"
            }
        }
        return buildJsonObject { put("scope", text) }
    }

    /**
     * Records that every started step of [runId] and of its child took effect with [found], as an operator does who found
     * its write, or, when [found] is null, that it never did.
     */
    private suspend fun reconcile(runId: String, found: String?): JsonObject = buildJsonObject {
        val stored = jdbcStore.loadRun(runId) ?: return@buildJsonObject
        underItsLease(runId) {
            for (step in stored.outcomeUnknown.map { it.step }) {
                if (found == null) jdbcStore.reconcileFailed(runId, step, "never arrived") else jdbcStore.reconcileCompleted(runId, step, found)
            }
        }
        put("reconciled", stored.outcomeUnknown.size)
        childOf(stored)?.let { put("child", reconcile(it, found)) }
    }

    /** Runs [block] as a change of [runId] from outside a turn must run: under the run's lease when it is a leased one. */
    private suspend fun underItsLease(runId: String, block: suspend () -> Unit) {
        val leased = (jdbcStore.loadRun(runId)?.run?.state as? JsonObject)?.get("leased")?.jsonPrimitive?.booleanOrNull == true
        if (leased) jdbcStore.withRunLease(runId) { block() } else block()
    }

    /** All a reader of run [runId] and of the child run it waits for can see. */
    private suspend fun view(runId: String): JsonObject = buildJsonObject {
        val stored = jdbcStore.loadRun(runId)
        put("run", stored?.let(::everything) ?: JsonNull)
        if (stored == null) return@buildJsonObject
        put("record", recordOf(runId))
        put("conversation", conversationOf(runId))
        childOf(stored)?.let { put("child", view(it)) }
    }

    /** The run's record without `read`, the moment of the reading, or the code with which this version refuses to read it. */
    private suspend fun recordOf(runId: String): JsonObject = try {
        JsonObject(jdbcStore.runRecord(runId) - "read")
    } catch (refused: KaitException) {
        buildJsonObject { put("refused", refused.code) }
    }

    private fun everything(stored: StoredRun): JsonObject = buildJsonObject {
        put("status", stored.run.status.name)
        put("version", stored.run.version)
        put("state", stored.run.state)
        put(
            "steps",
            JsonArray(
                stored.steps.map { step ->
                    buildJsonObject {
                        put("step", "${step.step.id}@${step.step.version}")
                        put("kind", step::class.simpleName)
                        put("intent", step.intent ?: JsonNull)
                        put("runVersion", step.runVersion)
                        put("result", resultOf(step))
                    }
                },
            ),
        )
        put(
            "approvals",
            JsonArray(
                stored.approvals.map {
                    buildJsonObject {
                        put("approvalId", it.approvalId)
                        put("state", it.state.name)
                        put("binding", it.binding.toString())
                        put("expiresAt", it.expiresAt.toString())
                        put("decidedBy", it.decidedBy)
                        put("decidedAt", it.decidedAt?.toString())
                        put("editedArguments", it.editedArguments ?: JsonNull)
                    }
                },
            ),
        )
    }

    /** What became of run [runId], without the ids, times and versions that differ between two runs that went alike. */
    private suspend fun story(runId: String): JsonObject = buildJsonObject {
        val stored = jdbcStore.loadRun(runId)
        put("status", stored?.run?.status?.name)
        put("arrivals", JsonArray(outside.arrivals(runId).map(::JsonPrimitive)))
        put("heard", JsonArray(outside.heard(runId).map(::JsonPrimitive)))
        if (stored == null) return@buildJsonObject
        put(
            "steps",
            JsonArray(
                stored.steps.map { step ->
                    buildJsonObject {
                        put("step", step.step.id)
                        put("kind", step::class.simpleName)
                        put("result", resultOf(step))
                    }
                },
            ),
        )
        put("approvals", JsonArray(stored.approvals.map { JsonPrimitive(it.state.name) }))
        val record = jdbcStore.runRecord(runId)
        put("summary", record.getValue("summary"))
        put("events", JsonArray(record.getValue("events").jsonArray.map { it.jsonObject.getValue("kind") }))
        put("conversation", conversationOf(runId))
        childOf(stored)?.let { put("child", story(it)) }
    }

    private fun resultOf(step: StepRecord): JsonElement = when (step) {
        is StepRecord.Completed -> step.result
        is StepRecord.Failed -> step.error
        is StepRecord.Started -> JsonNull
    }

    private suspend fun conversationOf(runId: String): JsonArray =
        JsonArray(jdbcConversations.load(conversation(runId)).messages.map { Json.encodeToJsonElement(Message.serializer(), it) })

    private suspend fun childOf(stored: StoredRun): String? =
        ((stored.run.state as? JsonObject)?.get("link") as? JsonObject)?.get("childId")?.jsonPrimitive?.contentOrNull
            ?.takeIf { stored.run.status != RunStatus.Finished && jdbcStore.loadRun(it) != null }

    companion object {
        private const val CLOCK_SKEW_SECONDS = 60L

        /** Holds the database's URL, which may name a password and so is no argument. */
        const val URL_VARIABLE: String = "KAIT_WORKER_DATABASE_URL"

        /**
         * Reads commands until the input ends. [args]: the dialect, the table prefix, the worker's name and how many
         * seconds its store's clock is behind the database's.
         */
        fun serve(
            args: Array<String>,
            desk: (RunLeases, ConversationStore, Outside, String, Stops) -> Desk = ::Desk,
            watch: (DataSource, Stops) -> DataSource = { source, _ -> source },
        ) {
            val out: PrintStream = System.out
            System.setOut(System.err)
            val database = Database(JdbcDialect.valueOf(args[0]), System.getenv(URL_VARIABLE), args[1])
            val worker = Worker(database, args[2], Duration.ofSeconds(args[3].toLong()), { line -> out.println(line); out.flush() }, desk, watch)
            generateSequence(::readlnOrNull).forEach { line ->
                val answer = worker.handle(Json.parseToJsonElement(line).jsonObject)
                out.println(answer)
                out.flush()
            }
        }

        @JvmStatic
        fun main(args: Array<String>) = serve(args)
    }
}
