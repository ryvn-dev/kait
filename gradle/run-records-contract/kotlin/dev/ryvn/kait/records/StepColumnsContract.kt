package dev.ryvn.kait.records

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.minutes

/**
 * The tool, the idempotency key and the outcome every [ExecutionStore] of this repository keeps beside a step's
 * payload, so that a step can be found and read without its payload. Each store's test extends it with a store over new
 * storage and a way to read what it keeps.
 */
@OptIn(ExperimentalKaitApi::class)
abstract class StepColumnsContract {
    /** A store over new, empty storage. */
    protected abstract fun columnStore(): ExecutionStore

    /** The tool, the idempotency key and the outcome kept for each step of [runId], by step id. */
    protected abstract fun stepColumns(runId: String): Map<String, List<String?>>

    /** The whole texts kept apart from the payloads of the steps of [runId], by step id; null for a step without one. */
    protected abstract fun stepOutputs(runId: String): Map<String, String?>

    protected open fun disposeColumns() {}

    @AfterEach
    fun disposeColumnStores() = disposeColumns()

    private val owner = TurnOwner(principal = "sam", tenant = "acme")

    /** Longer than an entry of a PostgreSQL index may be, and random, so that it does not shrink when compressed. */
    private val longKey = (1..400).joinToString("") { UUID.randomUUID().toString() }

    @Test
    fun `a write that runs after approval keeps its tool, its key and how it ended, and a refused one no key`() = runBlocking {
        val store = columnStore()
        for (decision in listOf("approve", "reject", "fail")) {
            val agent = bookingAgent(store) { hotel -> if (decision == "fail") throw ToolException("book_hotel", "$hotel is full") else "booked $hotel" }
            val paused = agent.start("Book the Grand", Unit, decision, owner = owner) as Turn.AwaitingApproval
            assertEquals(emptyMap<String, List<String?>>(), stepColumns(decision), "nothing is recorded before the decision")
            val approval = paused.approvals.single().approvalId
            agent.resume(
                decision, Unit, owner,
                if (decision == "reject") ApprovalDecision.reject(approval, by = "manager", message = "No.") else ApprovalDecision.approve(approval, by = "manager"),
            )
        }

        assertEquals(listOf("book_hotel", "book:Grand", "completed"), stepColumns("approve").values.single())
        assertEquals(listOf("book_hotel", null, "rejected"), stepColumns("reject").values.single())
        assertEquals(listOf("book_hotel", "book:Grand", "failed"), stepColumns("fail").values.single())
    }

    @Test
    fun `a started write has no outcome until its end is recorded, by the runtime or by a person`() = runBlocking {
        val store = columnStore()
        var v = store.saveRun("open", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        for (step in listOf("found", "lost", "open")) v = store.startStep("open", StepKey(step, 1), intent("pay", "pay:$step"), v)
        assertEquals(listOf("pay", "pay:open", null), stepColumns("open")["open"])

        store.reconcileCompleted("open", StepKey("found", 1), "paid")
        store.reconcileFailed("open", StepKey("lost", 1), "it never arrived")

        assertEquals(
            mapOf(
                "found" to listOf("pay", "pay:found", "completed"), "lost" to listOf("pay", "pay:lost", "failed"),
                "open" to listOf("pay", "pay:open", null),
            ),
            stepColumns("open"),
        )
    }

    @Test
    fun `a durable step and a read step have an outcome and no tool, whatever their results hold`() = runBlocking {
        val store = columnStore()
        val agent = createAgent<Unit> { model = FakeModel.ofSteps() }
        val misleading = buildJsonObject { put("v", 1); put("outcome", "rejected"); put("tool", "pay"); put("idempotencyKey", "k") }

        agent.runScope(store, "scope", Unit) {
            durableStep<JsonElement>("done", 1, boundTo = "a") { misleading }
            readStep<JsonElement>("read", 1, boundTo = "a") { misleading }
            runCatching { durableStep<String>("failed", 1, boundTo = "a") { throw ToolException("reserve", "no") } }
        }

        assertEquals(
            mapOf("done" to listOf(null, null, "completed"), "read" to listOf(null, null, "completed"), "failed" to listOf(null, null, "failed")),
            stepColumns("scope"),
        )
    }

    @Test
    fun `what an application records itself is kept as text it is, and its own words never become an outcome`() = runBlocking {
        val store = columnStore()
        var v = store.saveRun("own", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        v = store.startStep("own", StepKey("numbers", 1), buildJsonObject { put("tool", 7); put("idempotencyKey", true) }, v)
        v = store.startStep("own", StepKey("zero", 1), intent("pay\u0000", "k\u0000"), v)
        v = store.startStep("own", StepKey("long", 1), intent("pay", longKey), v)
        v = store.completeStep("own", StepKey("shipped", 1), buildJsonObject { put("v", 1); put("outcome", "shipped") }, v)
        v = store.completeStep("own", StepKey("odd", 1), buildJsonObject { put("v", 1); put("outcome", "rejected") }, v)
        store.failStep("own", StepKey("text", 1), JsonPrimitive("rejected"), v)

        assertEquals(
            mapOf(
                "numbers" to listOf(null, null, null), "zero" to listOf(null, null, null), "long" to listOf("pay", longKey, null),
                "shipped" to listOf(null, null, "completed"), "odd" to listOf(null, null, "completed"), "text" to listOf(null, null, "failed"),
            ),
            stepColumns("own"),
        )
    }

    @Test
    fun `the whole text of a call's end is kept apart, and loading the run does not bring it`() = runBlocking {
        val store = columnStore()
        val whole = "timetable ".repeat(4_000)
        val full = buildJsonObject { put("length", whole.length); put("sha256", "hash"); put("text", whole) }
        var v = store.saveRun("cut", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        v = store.completeStep("cut", StepKey("read", 1), end("completed", full), v)
        v = store.failStep("cut", StepKey("full", 1), end("failed", full), v)
        v = store.completeStep("cut", StepKey("own", 1), buildJsonObject { put("full", full) }, v)
        v = store.completeStep("cut", StepKey("short", 1), end("completed", buildJsonObject { put("length", 3); put("sha256", "hash") }), v)
        store.completeStep("cut", StepKey("zero", 1), end("completed", JsonObject(full + ("text" to JsonPrimitive("a\u0000b")))), v)

        assertEquals(mapOf("read" to whole, "full" to whole, "own" to null, "short" to null, "zero" to null), stepOutputs("cut"))
        val loaded = store.loadRun("cut")!!.steps.associate { it.step.id to if (it is StepRecord.Completed) it.result else (it as StepRecord.Failed).error }
        val moved = JsonObject(full - "text")
        assertEquals(end("completed", moved), loaded["read"])
        assertEquals(end("failed", moved), loaded["full"])
        assertEquals(buildJsonObject { put("full", full) }, loaded["own"], "a payload the runtime did not write stays as it is")
        assertEquals("a\u0000b", store.stepOutput("cut", StepKey("zero", 1)), "a text no column holds stays in the payload and is read from it")
        assertEquals(listOf(whole, null, null), listOf("read", "own", "short").map { store.stepOutput("cut", StepKey(it, 1)) })
    }

    @Test
    fun `an approval whose write starts keeps the write's tool and key, not the approval's`() = runBlocking {
        val store = columnStore()
        val step = StepKey("book", 1)
        var v = store.saveRun("bound", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        val binding = ApprovalBinding("bound", step, "book_hotel", "hash", "sam", "acme", "rates@1")
        v = store.requestApproval("bound", "approval-1", binding, Instant.now().plusSeconds(600), v)
        store.decideApproval("bound", "approval-1", approved = true, decidedBy = "manager")
        assertEquals(emptyMap<String, List<String?>>(), stepColumns("bound"))

        store.startStep("bound", step, buildJsonObject { put("tool", "book_hotel"); put("approvalId", "approval-1"); put("idempotencyKey", "k") }, v)

        assertEquals(mapOf("book" to listOf("book_hotel", "k", null)), stepColumns("bound"))
    }

    @Test
    fun `a run is found by the key of a write it made, and a refused write leaves no key to find`() = runBlocking {
        val store = columnStore()
        for (decision in listOf("approve", "reject", "fail")) {
            val agent = bookingAgent(store) { hotel -> if (decision == "fail") throw ToolException("book_hotel", "$hotel is full") else "booked $hotel" }
            val approval = (agent.start("Book the Grand", Unit, decision, owner = owner) as Turn.AwaitingApproval).approvals.single().approvalId
            assertEquals(false, decision in store.listRuns(limit = 10, idempotencyKey = "book:Grand").map { it.runId }, "a paused call used no key yet")
            agent.resume(
                decision, Unit, owner,
                if (decision == "reject") ApprovalDecision.reject(approval, by = "manager", message = "No.") else ApprovalDecision.approve(approval, by = "manager"),
            )
        }

        val found = store.listRuns(limit = 10, idempotencyKey = "book:Grand")

        assertEquals(listOf("approve" to RunStatus.Finished, "fail" to RunStatus.Finished), found.map { it.runId to it.status })
        assertEquals(
            listOf(ToolCallOutcome.Completed, ToolCallOutcome.Failed),
            found.map { store.loadRun(it.runId)!!.toolWrites().single { write -> write.idempotencyKey == "book:Grand" }.outcome },
        )
    }

    /** 512 characters are the most the JDBC store keeps in its index; a character outside the BMP is one, and two of a String. */
    @Test
    fun `a run is found by a key of any length and any characters, and only by the whole key`() = runBlocking {
        val store = columnStore()
        val wide = "\uD83D\uDE00"
        val keys = listOf(
            "k", "K", "k ", "k%", "k'; --", "", "\u00e9", "e\u0301", "k".repeat(511), "k".repeat(512), "k".repeat(513), longKey, longKey.dropLast(1),
            wide.repeat(256), wide.repeat(257), wide.repeat(512), wide.repeat(513),
        )
        keys.forEachIndexed { at, key ->
            val v = store.saveRun("run-${at + 10}", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
            store.startStep("run-${at + 10}", StepKey("pay", 1), intent("pay", key), v)
        }

        keys.forEachIndexed { at, key ->
            val found = store.listRuns(limit = 10, idempotencyKey = key).map { it.runId }
            assertEquals(listOf("run-${at + 10}"), found, "the key of ${key.length} characters that starts with '${key.take(4)}'")
        }
        assertEquals(emptyList<RunSnapshot>(), store.listRuns(limit = 10, idempotencyKey = longKey + "x"))
    }

    private fun end(outcome: String, full: JsonObject) =
        buildJsonObject { put("v", 1); put("outcome", outcome); put("text", "time"); put("full", full) }

    private fun intent(tool: String, key: String) = buildJsonObject { put("v", 1); put("tool", tool); put("idempotencyKey", key) }

    private fun bookingAgent(store: ExecutionStore, book: suspend (String) -> String): Agent<Unit> = createAgent<Unit> {
        model = FakeModel.ofSteps(FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand") }), FakeStep.reply("Done."))
        executionStore = store
        tools {
            val handler: suspend (RecordedBooking, Unit, String) -> String = { booking, _, _ -> book(booking.hotel) }
            writeTool<RecordedBooking>(
                "book_hotel", "Books the hotel.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                approval = requireApproval(
                    principal = { _, _ -> owner.principal },
                    tenant = { _, _ -> owner.tenant },
                    domainVersion = { _, _ -> "rates@1" },
                    approvers = { _, by -> by.startsWith("manager") },
                    expiresIn = 30.minutes,
                ),
                handler = handler,
            )
        }
    }
}
