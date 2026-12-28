@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.FileStore
import dev.ryvn.kait.FileStoreProvider
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.ToolApproval
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.UnknownContentPart
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.decide
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.released.Desk
import dev.ryvn.kait.released.Entry
import dev.ryvn.kait.released.Errand
import dev.ryvn.kait.released.Outside
import dev.ryvn.kait.released.Price
import dev.ryvn.kait.released.Stops
import dev.ryvn.kait.released.Worker
import dev.ryvn.kait.runScope
import dev.ryvn.kait.strategies.readChildren
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.toolFile
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A [Worker] process of this build whose application already uses what the released version does not have. */
internal object NewestWorker {
    lateinit var database: Database

    @JvmStatic
    fun main(args: Array<String>) {
        database = Database(JdbcDialect.valueOf(args[0]), System.getenv(Worker.URL_VARIABLE), args[1])
        Worker.serve(args, desk = ::NewestDesk)
    }
}

/**
 * The worker's store, a wrapper compiled against the released version, as its application offers a file store after the
 * upgrade: the files go to the tables of the same database.
 */
private class WithFiles(private val inner: RunLeases) : RunRecords by (inner as RunRecords), RunLeases, FileStoreProvider {
    override val fileStore: FileStore by lazy { NewestWorker.database.let { JdbcFileStore(it.dataSource(), it.dialect, it.prefix) } }

    override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = inner.withRunLease(runId, block)

    override suspend fun checkRunLease(runId: String) = inner.checkRunLease(runId)
}

/**
 * A [Desk] that asks about a payment once all of the turn's payments come to more than [Desk.SMALL], counts them toward a
 * limit no turn comes to, can take a read step, and whose notes answer with more than a model is sent. That on "b" answers
 * with a part, a file it keeps and artifacts too.
 */
private class NewestDesk(store: RunLeases, conversations: ConversationStore, outside: Outside, worker: String, stops: Stops) :
    Desk(WithFiles(store), conversations, outside, worker, stops) {

    override fun ToolsBuilder<String>.payTool() {
        writeTool<Price>(
            "pay", "Pay for an item",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { price, _ -> "pay:${price.run}:${price.item}" },
            approval = approvalOfPayments(),
            limits = listOf(limitTotal(max = 10_000, key = { price, _ -> "paid/${price.run}" }, amount = { price, _ -> price.amount.toLong() })),
        ) { price, _, key -> write("paid", price.run, price.item, key) }
    }

    override fun ToolsBuilder<String>.approvalOfPayments(): ToolApproval<Price, String> = requireApproval(
        principal = { _, principal -> principal },
        tenant = { _, _ -> TENANT },
        domainVersion = { price, _ -> "price@${price.amount}" },
        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
        expiresIn = APPROVAL_LIFE,
        because = { price, earlier -> "${total(price, earlier)} in total" },
        onlyWhen = { price, _, earlier -> total(price, earlier) > SMALL },
    )

    override fun ToolsBuilder<String>.noteTool() {
        writeTool<Entry, ToolContent>(
            "note", "Write a note",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { entry, _ -> "note:${entry.run}:${entry.item}" },
        ) { entry, _, key ->
            val noted = ToolContent(write("noted", entry.run, entry.item, key) + "\n" + "x".repeat(NOTE_CHARS))
            if (entry.item == "a") return@writeTool noted
            val place = UnknownContentPart("place", buildJsonObject { put("shelf", 3) })
            noted.withParts(listOf(place, toolFile("the note on ${entry.item}".toByteArray(), name = "note.txt"))).withArtifact("by", "alice")
        }
    }

    private fun total(price: Price, earlier: List<Price>): Int = earlier.sumOf { it.amount } + price.amount

    /** A read step under the id, the version and the input of the durable step that [Worker] takes in a "scope". */
    override suspend fun does(what: String, runId: String): JsonObject {
        if (what == "readChildren") return readChildren(runId)
        if (what == "saveFile" || what == "readFile") return file(what, runId)
        if (what == "plan" || what == "approvePlan") return plan(runId, approve = what == "approvePlan")
        if (what != "readStep") return super.does(what, runId)
        val read = owning(runId) {
            createAgent { model = FakeModel(emptyList()) }.runScope(store, runId) {
                readStep<String>("reserve", 1, boundTo = "a") { "3 of a left" }
            }
        }
        return buildJsonObject { put("read", read) }
    }

    /** Runs [block] under the lease of [runId] when its turn was started under one, as this build starts every turn. */
    private suspend fun <T> owning(runId: String, block: suspend () -> T): T {
        val leased = store.loadRun(runId)?.run?.state?.jsonObject?.get("leased")?.jsonPrimitive?.boolean == true
        return if (leased) store.withRunLease(runId) { block() } else block()
    }

    /** Saves a file of three chunk rows under the run, or reads it back; "kept" is whether its bytes are the ones saved. */
    private suspend fun file(what: String, runId: String): JsonObject {
        val bytes = ByteArray(2 * 1024 * 1024 + 9) { (it * 7).toByte() }
        val id = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val files = NewestWorker.database.let { JdbcFileStore(it.dataSource(), it.dialect, it.prefix) }
        if (what == "saveFile") files.save(runId, FileContentPart(id, bytes.size.toLong(), "application/octet-stream", run = runId)) { ByteArrayInputStream(bytes) }
        val read = files.open(runId, id)?.use { it.readBytes() }
        return buildJsonObject { put("kept", read?.contentEquals(bytes) ?: false) }
    }

    /** A plan of one step whose turn makes a payment a person approves, gone on with after the approval when [approve]. */
    private suspend fun plan(runId: String, approve: Boolean): JsonObject {
        val payer = agentFor(Errand.Payment)
        suspend fun enter() = payer.runScope(store, runId, PRINCIPAL) { turnStep("pay", 1, Errand.Payment.message(runId), owner) }
        var turn = enter()
        if (approve && turn is Turn.AwaitingApproval) {
            payer.decide(turn.runId, owner, *turn.approvals.map { ApprovalDecision.approve(it.approvalId, by = "manager-bob") }.toTypedArray())
            turn = enter()
        }
        return buildJsonObject {
            put("turn", turn::class.simpleName)
            put("turnRun", turn.runId)
        }
    }

    companion object {
        /** More than an agent sends its model by default. */
        const val NOTE_CHARS = 100_000
    }

    /** Two branches under the id of that durable step: their rows are `reserve/x@1` and `reserve/y@1`, the kept keys `reserve@1`. */
    private suspend fun readChildren(runId: String): JsonObject {
        var asked = 0
        val kept = owning(runId) {
            createAgent { model = FakeModel(emptyList()) }.runScope(store, runId) {
                readChildren<String>(
                    "reserve", 1, boundTo = "a",
                    "x" to { asked++; "3 of a at x" },
                    "y" to { asked++; "1 of a at y" },
                )
            }
        }
        return buildJsonObject {
            put("kept", kept.entries.joinToString { "${it.key}: ${it.value}" })
            put("asked", asked)
        }
    }
}
