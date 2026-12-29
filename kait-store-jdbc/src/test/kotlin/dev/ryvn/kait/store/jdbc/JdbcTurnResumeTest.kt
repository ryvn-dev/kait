@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishExpiredTurns
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.recoverTurns
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.streamTurn
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A paused turn resumed by a fresh agent over a fresh store on the same database, as another process would. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcTurnResumeTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val clock = TurnClock(Instant.parse("2026-01-05T10:00:00Z"))
    private val booked = CopyOnWriteArrayList<String>()
    private val next = AtomicInteger()
    private val script = listOf(
        ModelResponse(
            Message.Assistant(
                "",
                listOf(
                    ToolCall("c1", "create_booking", buildJsonObject { put("hotel", "hotel-1"); put("price", 200) }),
                    ToolCall("c2", "find_hotels", buildJsonObject { put("city", "Lisbon") }),
                    ToolCall("c3", "create_booking", buildJsonObject { put("hotel", "hotel-2"); put("price", 300) }),
                ),
            ),
            finishReason = FinishReason.ToolCalls,
        ),
    )

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock)

    private fun model(): ChatModel = FakeModel { _ ->
        script.getOrElse(next.getAndIncrement()) { ModelResponse(Message.Assistant("done")) }
    }

    private fun agent(store: JdbcExecutionStore): Agent<String> = createAgent<String> {
        model = model()
        executionStore = store
        tools {
            readTool<TurnSearch>("find_hotels", "Find hotels in a city") { _ -> "hotel-1, hotel-2" }
            writeTool<TurnBooking>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, principal -> "book:$principal:${request.hotel}" },
                approval = requireApproval(
                    principal = { _, principal -> principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { request, _ -> "quote@${request.price}" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
            ) { request, _, _ ->
                booked += request.hotel
                "booked ${request.hotel}"
            }
        }
    }

    private val owner = TurnOwner(principal = "alice", tenant = "acme")

    @Test
    fun `a turn paused in one process is decided and finished in another, each write once`(): Unit = runBlocking {
        val paused = assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = "turn-1", owner = owner))
        assertEquals(listOf("c1", "c3"), paused.approvals.map { it.toolCallId })
        assertEquals(RunStatus.Waiting, process().loadRun("turn-1")!!.run.status)
        val (first, second) = paused.approvals.map { it.approvalId }

        val refused = assertFailsWith<ExecutionConflictException> {
            agent(process()).resume("turn-1", "alice", owner, ApprovalDecision.approve(first, by = "intern"))
        }
        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        val done = assertIs<Turn.Completed>(
            agent(process()).resume(
                "turn-1", "alice", owner, ApprovalDecision.approve(first, by = "manager-bob"), ApprovalDecision.reject(second, by = "manager-bob", message = "One is enough"),
            ),
        )

        assertEquals(listOf("hotel-1"), booked)
        val outputs = done.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2", "c3"), outputs.map { it.toolCallId })
        assertEquals(listOf("booked hotel-1", "hotel-1, hotel-2"), outputs.take(2).map { it.text })
        assertTrue("One is enough" in outputs[2].text, outputs[2].text)
        assertEquals(ApprovalState.Denied, process().loadApproval("turn-1", second)!!.state)
        assertEquals(RunStatus.Finished, process().loadRun("turn-1")!!.run.status)
        val again = assertFailsWith<ExecutionConflictException> { agent(process()).resume("turn-1", "alice", owner) }
        assertEquals(ExecutionConflictReason.RunFinished, again.reason)
        assertEquals(listOf("hotel-1"), booked)
    }

    /** An agent that notes with one plain write, over a store of its own, as another process would build it. */
    private fun noting(model: ChatModel, store: JdbcExecutionStore = process()): Agent<String> = createAgent<String> {
        this.model = model
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<TurnSearch>(
                "note", "Notes a city", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { note, _ -> "note:${note.city}" },
            ) { note, _, _ ->
                booked += note.city
                inNote()
                "noted ${note.city}"
            }
        }
    }

    private var inNote: suspend () -> Unit = {}

    private suspend fun Agent<String>.begin(runId: String): Turn = start("Note it", context = "alice", runId = runId, owner = owner)

    private suspend fun Agent<String>.recover(): List<RecoveredTurn> = recoverTurns { it!!.principal }

    private fun reply(text: String) = ModelResponse(Message.Assistant(text))

    private val unasked = FakeModel { error("this model must not be asked") }

    private fun leaseEnd(runId: String): Instant = newDataSource().connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT until_ms FROM ${tablePrefix}run_leases WHERE run_id = '$runId'").use { rows ->
                rows.next()
                Instant.ofEpochMilli(rows.getLong(1))
            }
        }
    }

    /** Ends the lease of [runId] as time does when its process was killed: this test's own process goes on renewing one. */
    private fun outlive(runId: String) = newDataSource().connection.use { connection ->
        connection.createStatement().use { it.executeUpdate("UPDATE ${tablePrefix}run_leases SET until_ms = 0 WHERE run_id = '$runId'") }
    }

    @Test
    fun `a turn at work is refused to a second process before its model is asked, and its caller gets the answer`(): Unit = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val first = async {
            noting(FakeModel { asked.complete(Unit); go.await(); reply("first") }).begin("turn-1")
        }
        asked.await()
        val until = leaseEnd("turn-1")

        val refused = assertFailsWith<ExecutionConflictException> { noting(unasked).resume("turn-1", "alice", owner) }
        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertNull(refused.step)
        assertEquals(until, refused.leaseUntil)
        assertEquals(until, assertIs<RecoveredTurn.StillRunning>(noting(unasked).recover().single()).until)

        go.complete(Unit)
        assertEquals("first", assertIs<Turn.Completed>(first.await()).result.text)
    }

    /** Leaves the lease of [runId] as a process that was killed does: held until [until], and renewed by nobody. */
    private fun killedHolding(runId: String, until: Instant) = newDataSource().connection.use { connection ->
        connection.createStatement().use {
            it.executeUpdate("UPDATE ${tablePrefix}run_leases SET nonce = 'killed', until_ms = ${until.toEpochMilli()} WHERE run_id = '$runId'")
        }
    }

    /** Why a second start of turn [runId] in another process is refused, by `start` as by `streamTurn`; neither asks its model. */
    private suspend fun startedAgain(runId: String): ExecutionConflictException {
        val streamed = assertFailsWith<ExecutionConflictException> {
            noting(unasked).streamTurn("Note it", context = "alice", runId = runId, owner = owner).collect()
        }
        val started = assertFailsWith<ExecutionConflictException> { noting(unasked).begin(runId) }
        assertEquals(started.reason to started.leaseUntil, streamed.reason to streamed.leaseUntil)
        assertNull(started.step)
        return started
    }

    @Test
    fun `a second start of a turn at work is StepRunning until its lease ends, and of a finished one RunFinished`(): Unit = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val first = async {
            noting(FakeModel { asked.complete(Unit); go.await(); reply("first") }).begin("turn-1")
        }
        asked.await()
        val until = leaseEnd("turn-1")

        val atWork = startedAgain("turn-1")
        go.complete(Unit)
        assertEquals("first", assertIs<Turn.Completed>(first.await()).result.text)
        val finished = startedAgain("turn-1")

        assertEquals(ExecutionConflictReason.StepRunning to until, atWork.reason to atWork.leaseUntil)
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
    }

    @Test
    fun `a second start of a killed process's turn is StepRunning while its lease lasts, then StaleVersion, and a resume goes on`(): Unit = runBlocking {
        assertFailsWith<ProviderException> { noting(FakeModel { throw ProviderException(503, "cut off") }).begin("turn-1") }
        val until = Instant.ofEpochMilli(Instant.now().toEpochMilli()).plusSeconds(30)
        killedHolding("turn-1", until)

        val leased = startedAgain("turn-1")
        outlive("turn-1")
        val over = startedAgain("turn-1")

        assertEquals(ExecutionConflictReason.StepRunning to until, leased.reason to leased.leaseUntil)
        assertEquals(ExecutionConflictReason.StaleVersion to null, over.reason to over.leaseUntil)
        val resumed = noting(FakeModel { reply("second") }).resume("turn-1", "alice", owner)
        assertEquals("second", assertIs<Turn.Completed>(resumed).result.text)
    }

    @Test
    fun `a second start of a turn that waits for a person is StaleVersion, and the turn still waits`(): Unit = runBlocking {
        assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = "turn-1", owner = owner))

        val refused = startedAgain("turn-1")

        assertEquals(ExecutionConflictReason.StaleVersion to null, refused.reason to refused.leaseUntil)
        assertEquals(RunStatus.Waiting, process().loadRun("turn-1")!!.run.status)
    }

    @Test
    fun `the turn of a killed process goes on in another, and its open write is returned and not settled`(): Unit = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val inModel = async { runCatching { noting(FakeModel { asked.complete(Unit); awaitCancellation() }).begin("turn-1") } }
        asked.await()
        assertIs<RecoveredTurn.StillRunning>(noting(unasked).recover().single())
        outlive("turn-1")
        assertIs<Turn.Completed>(assertIs<RecoveredTurn.Resumed>(noting(FakeModel { reply("second") }).recover().single()).turn)
        inModel.cancel()

        val entered = CompletableDeferred<Unit>()
        inNote = { entered.complete(Unit); awaitCancellation() }
        val call = ModelResponse(
            Message.Assistant("", listOf(ToolCall("c1", "note", buildJsonObject { put("city", "Lisbon") }))), finishReason = FinishReason.ToolCalls,
        )
        val inWrite = async { runCatching { noting(FakeModel { call }).begin("turn-2") } }
        entered.await()
        outlive("turn-2")

        val until = assertNotNull(assertIs<RecoveredTurn.StillRunning>(noting(unasked).recover().single()).until, "the write may still take effect")
        clock.now = until
        val open = assertIs<RecoveredTurn.NeedsAPerson>(noting(unasked).recover().single()).openWrites.single()

        assertEquals("note:Lisbon", open.idempotencyKey)
        assertIs<StepRecord.Started>(process().loadRun("turn-2")!!.stepRecord(open.step))
        process().reconcileCompleted(open.runId, open.step, "noted Lisbon")
        assertIs<RecoveredTurn.Resumed>(noting(FakeModel { reply("done") }).recover().single())
        assertEquals(listOf("Lisbon"), booked)
        inWrite.cancel()
    }

    @Test
    fun `of two processes that recover at once exactly one resumes each turn`(): Unit = runBlocking {
        val runs = List(8) { "turn-$it" }
        for (run in runs) assertFailsWith<Exception> { noting(FakeModel { throw ProviderException(503, "cut off") }).begin(run) }
        val asked = AtomicInteger()

        val found = withContext(Dispatchers.Default) {
            List(2) { async { noting(FakeModel { asked.incrementAndGet(); reply("done") }).recover() } }.awaitAll()
        }.flatten()

        assertEquals(runs, found.filterIsInstance<RecoveredTurn.Resumed>().map { it.runId }.sorted())
        assertTrue(found.all { it is RecoveredTurn.Resumed || it is RecoveredTurn.StillRunning }, "$found")
        assertEquals(runs.size, asked.get(), "each turn asked its model once")
    }

    @Test
    fun `two processes sweeping at once finish each expired turn once, and leave the live one to be decided`(): Unit = runBlocking {
        listOf("turn-1", "turn-2", "turn-3").forEach { runId ->
            next.set(0)
            assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = runId, owner = owner))
        }
        clock.now = Instant.parse("2026-01-05T10:20:00Z")
        next.set(0)
        val live = assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = "turn-4", owner = owner))
        clock.now = Instant.parse("2026-01-05T10:40:00Z")

        val swept = withContext(Dispatchers.Default) {
            listOf(process(), process()).map { store -> async { store.finishExpiredTurns(grace = 5.minutes) } }.awaitAll()
        }

        assertEquals(listOf("turn-1", "turn-2", "turn-3"), swept.flatten().sorted())
        assertEquals(setOf("turn-4"), process().listApprovals(limit = 10, principal = "alice").map { it.binding.runId }.toSet())
        val finished = assertFailsWith<ExecutionConflictException> { agent(process()).resume("turn-1", "alice", owner) }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        val (first, second) = live.approvals.map { it.approvalId }
        next.set(1)
        assertIs<Turn.Completed>(
            agent(process()).resume(
                "turn-4", "alice", owner, ApprovalDecision.approve(first, by = "manager-bob"), ApprovalDecision.approve(second, by = "manager-bob"),
            ),
        )
        assertEquals(listOf("hotel-1", "hotel-2"), booked)
    }

    /** An agent whose model asks to pay [amount], spelled as given, once, and whose write needs a person. */
    private fun payingAgent(amount: String): Agent<String> = createAgent<String> {
        model = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("p1", "pay", payment(amount)))), finishReason = FinishReason.ToolCalls,
                )
            }
        }
        executionStore = process()
        tools {
            externalTool(
                "pay", "Pay an amount", buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, principal -> "pay:$principal" },
                approval = requireApproval(
                    principal = { _, principal -> principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "invoice@1" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                    editable = true,
                ),
            ) { arguments, _, _ ->
                booked += arguments.toString()
                "paid"
            }
        }
    }

    private fun payment(amount: String): JsonObject = Json.parseToJsonElement("""{"to":"shop","amount":$amount}""").jsonObject

    @Test
    fun `a payment approved in another process runs once with the digits the person approved`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            booked.clear()
            val runId = "paid-$amount"
            val paused = assertIs<Turn.AwaitingApproval>(payingAgent(amount).start("Pay it", context = "alice", runId = runId, owner = owner))
            val shown = payingAgent(amount).pendingApprovals(runId, owner).single()
            assertEquals(payment(amount).toString(), shown.arguments.toString())

            assertIs<Turn.Completed>(
                payingAgent(amount).resume(runId, "alice", owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")),
            )

            assertEquals(listOf(payment(amount).toString()), booked.toList())
            assertEquals(ApprovalState.Approved, process().loadApproval(runId, shown.approvalId)!!.state)
        }
    }

    @Test
    fun `a payment rejected in another process ends the turn however its amount is written`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            val runId = "rejected-$amount"
            val paused = assertIs<Turn.AwaitingApproval>(payingAgent(amount).start("Pay it", context = "alice", runId = runId, owner = owner))

            val done = assertIs<Turn.Completed>(
                payingAgent(amount).resume(
                    runId, "alice", owner,
                    ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-bob", message = "Too much"),
                ),
            )

            assertTrue("Too much" in done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
            assertEquals(RunStatus.Finished, process().loadRun(runId)!!.run.status)
        }
        assertEquals(emptyList(), booked.toList())
    }

    @Test
    fun `a payment an approver edited in another process runs with the digits the approver wrote`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            booked.clear()
            val runId = "edited-$amount"
            val paused = assertIs<Turn.AwaitingApproval>(payingAgent("5").start("Pay it", context = "alice", runId = runId, owner = owner))

            assertIs<Turn.Completed>(
                payingAgent("5").resume(
                    runId, "alice", owner,
                    ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob", arguments = payment(amount)),
                ),
            )

            assertEquals(listOf(payment(amount).toString()), booked.toList())
        }
    }

    /** One process's part of run [runId]: a payment planned in a durable step, then paid once a person approved it. */
    private suspend fun payPlanned(runId: String, amount: String): ApprovalCall = payingAgent(amount).runScope(process(), runId, "alice") {
        val plan = durableStep<JsonObject>("plan", 1, boundTo = "plan") { payment(amount) }
        callAfterApproval("pay", 1, "pay", plan, "alice", "acme", "invoice@1", Instant.parse("2099-01-05T11:00:00Z"))
    }

    @Test
    fun `a payment planned in a durable step is approved once and runs with the digits planned`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            booked.clear()
            val runId = "planned-$amount"
            val waiting = assertIs<ApprovalCall.Waiting>(payPlanned(runId, amount))
            process().decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")

            assertIs<ApprovalCall.Done>(payPlanned(runId, amount), "the approval of $amount was not found again")

            assertEquals(listOf(payment(amount).toString()), booked.toList())
        }
    }

    @Test
    fun `a turn without a conversation whose limit expires in an afterAgent hook is finished with its answer`(): Unit = runBlocking {
        val hooks = AtomicInteger()
        val slow = createAgent<Unit> {
            model = FakeModel { ModelResponse(Message.Assistant("done")) }
            maxRetries = 0
            timeout = 2.seconds
            executionStore = process()
            middleware { afterAgent { state -> state.also { hooks.incrementAndGet(); delay(2500.milliseconds) } } }
        }

        val turn = slow.start("go", Unit, "limit", owner = null)

        assertEquals("done", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(RunStatus.Finished, process().loadRun("limit")!!.run.status)
        assertEquals(1, hooks.get())
    }

    /** Conversations on the same database whose next save loses its answer, once it [landed] or before. */
    private inner class LosingConversations(private val landed: Boolean) : ConversationStore {
        private val kept = JdbcConversationStore(newDataSource(), dialect, "${tablePrefix}conversations")
        var losing = true

        override suspend fun load(conversationId: String): VersionedConversation = kept.load(conversationId)

        override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
            if (losing && !landed) throw IOException("connection reset")
            return kept.save(conversationId, messages, expectedVersion).also { if (losing) throw IOException("connection reset") }
        }
    }

    @Test
    fun `a turn whose conversation save lost its answer is finished in another process, unless the conversation moved`(): Unit = runBlocking {
        JdbcConversationStore(newDataSource(), dialect, "${tablePrefix}conversations").createSchema()
        for (landed in listOf(true, false)) for (moved in listOf(false, true)) {
            val id = "landed-$landed-moved-$moved"
            val writes = AtomicInteger()
            val requests = AtomicInteger()
            val conversations = LosingConversations(landed)
            fun fresh() = createAgent<String> {
                model = FakeModel { request ->
                    requests.incrementAndGet()
                    if (request.messages.any { it is Message.ToolOutput }) ModelResponse(Message.Assistant("done")) else script.first().let { first ->
                        ModelResponse(Message.Assistant("", first.message.toolCalls.take(1)), finishReason = first.finishReason)
                    }
                }
                maxRetries = 0
                executionStore = process()
                checkpointer = ConversationStoreCheckpointer(conversations)
                tools {
                    writeTool<TurnBooking>(
                        "create_booking", "Book a hotel", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { request, _ -> "$id:${request.hotel}" },
                    ) { request, _, _ -> writes.incrementAndGet(); "booked ${request.hotel}" }
                }
            }
            assertFailsWith<CheckpointException> { fresh().start("Book it", "alice", id, id, owner) }
            conversations.losing = false
            val open = conversations.load(id)
            if (moved) conversations.save(id, open.messages + Message.User("Another turn"), open.version)

            if (moved) {
                val before = conversations.load(id)
                assertFailsWith<ConversationVersionConflictException> { fresh().resume(id, "alice", owner) }
                assertEquals(before, conversations.load(id), id)
                assertEquals(RunStatus.Running, process().loadRun(id)!!.run.status, id)
            } else {
                val turn = assertIs<Turn.Completed>(fresh().resume(id, "alice", owner), id)
                assertEquals("done", turn.result.text, id)
                assertEquals(turn.result.messages, conversations.load(id).messages, id)
                assertEquals(1, conversations.load(id).messages.count { it is Message.User }, id)
                assertEquals(RunStatus.Finished, process().loadRun(id)!!.run.status, id)
            }
            assertEquals(1 to 2, writes.get() to requests.get(), id)
        }
    }

    @Test
    fun `a step reconciled in another process returns the digits it was reconciled with`(): Unit = runBlocking {
        val plan = StepKey("plan", 1)
        for (amount in AMOUNTS) {
            val runId = "reconciled-$amount"
            runCatching {
                payingAgent(amount).runScope(process(), runId, "alice") {
                    durableStep<JsonObject>("plan", 1, boundTo = "plan") { error("connection lost") }
                }
            }
            assertIs<StepRecord.Started>(process().loadRun(runId)!!.stepRecord(plan))

            process().reconcileCompleted(runId, plan, payment(amount))

            val read = payingAgent(amount).runScope(process(), runId, "alice") {
                durableStep<JsonObject>("plan", 1, boundTo = "plan") { error("a completed step must not run again") }
            }
            assertEquals(payment(amount).toString(), read.toString())
        }
    }

    private companion object {
        /** Spellings of a JSON number that a double, or a double's own spelling, does not keep, and two that it does. */
        val AMOUNTS = listOf(
            "100", "19.9", "19.90", "100.00", "1e2", "0.123456789012345678", "9007199254740993", "123456789012345678901234567890",
        )
    }
}

private class TurnClock(@Volatile var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

@Serializable
private data class TurnSearch(val city: String)

@Serializable
private data class TurnBooking(val hotel: String, val price: Int)
