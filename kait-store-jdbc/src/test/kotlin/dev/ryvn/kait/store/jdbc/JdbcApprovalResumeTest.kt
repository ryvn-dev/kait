@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A run waiting for approval, resumed by other processes: each process builds its own data source, store and agent. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcApprovalResumeTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val clock = TestClock(at("11:00"))
    private val desk = Desk()
    private val quote = Quote("quote-7@1", 240, at("12:00"))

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

    private suspend fun run(store: ExecutionStore, model: ChatModel = FakeModel.ofSteps(), quote: Quote = this.quote) =
        desk.agent(model, clock).runScope(store, RUN, "alice") { book(quote) }

    /** A first process whose store pauses right after it recorded Executing, before the handler is called. */
    private class PausedAfterStart(private val store: ExecutionStore) : ExecutionStore by store {
        val written = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
            val version = store.startStep(runId, step, intent, expectedVersion)
            written.complete(Unit)
            resume.await()
            return version
        }
    }

    private suspend fun approved() {
        val waiting = assertIs<ApprovalCall.Waiting>(run(process(), FakeModel.ofSteps(planHotel)))
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
    }

    @Test
    fun `a second process resuming while the first holds the lease gets StepRunning and the tool runs once`(): Unit = runBlocking {
        withTimeout(30.seconds) {
            approved()
            val first = PausedAfterStart(process())
            val owner = async(Dispatchers.Default) { run(first) }
            first.written.await()
            clock.set(at("11:02"))

            val running = assertFailsWith<ExecutionConflictException> { run(process()) }

            assertEquals(ExecutionConflictReason.StepRunning, running.reason)
            assertEquals(0, desk.bookings.get())
            first.resume.complete(Unit)
            assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(owner.await()).result.text)
            clock.set(at("11:10"))
            assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(run(process())).result.text)
            assertEquals(1, desk.bookings.get())
        }
    }

    @Test
    fun `after the first process's lease ended a second process sees an unknown outcome and neither books`(): Unit = runBlocking {
        withTimeout(30.seconds) {
            approved()
            val first = PausedAfterStart(process())
            val owner = async(Dispatchers.Default) { runCatching { run(first) } }
            first.written.await()
            clock.set(at("11:03"))

            val unknown = assertFailsWith<ExecutionConflictException> { run(process()) }

            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
            first.resume.complete(Unit)
            val refused = assertIs<ExecutionConflictException>(owner.await().exceptionOrNull())
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refused.reason)
            assertEquals(0, desk.bookings.get())
        }
    }

    @Test
    fun `a step started without an owner and a lease, as 0_1_0-alpha_1 recorded it, is an unknown outcome at once`(): Unit = runBlocking {
        approved()
        val intent = buildJsonObject {
            put("v", 1)
            put("idempotencyKey", "$RUN:book@1")
        }
        process().startStep(RUN, BOOK, intent, process().loadRun(RUN)!!.run.version)

        val unknown = assertFailsWith<ExecutionConflictException> { run(process()) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertIs<StepRecord.Started>(process().loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `a second process resumes the approved booking from the same snapshot and books once`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)

        val restarted = process()
        val resumable = restarted.listResumableRuns(limit = 10).single()
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val restartedModel = FakeModel.ofSteps()
        val resumed = run(restarted, restartedModel)
        val again = run(process())

        assertEquals(RUN, resumable.runId)
        assertEquals(RunStatus.Waiting, resumable.status)
        assertIs<ApprovalCall.Done>(resumed)
        assertEquals(ToolCallOutcome.Completed, resumed.result.outcome)
        assertEquals("booked hotel-1 for 240", resumed.result.text)
        assertIs<ApprovalCall.Done>(again)
        assertEquals("booked hotel-1 for 240", again.result.text)
        assertTrue(restartedModel.requests.isEmpty(), "the restarted process asked the model again for a recorded step")
        assertEquals(1, desk.searches.get())
        assertEquals(1, desk.bookings.get())
        assertEquals(listOf("$RUN:book@1"), desk.keys.toList())
    }

    @Test
    fun `two processes resuming one approved run at once book once`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val release = CompletableDeferred<Unit>()
        desk.hold = release
        val finished = AtomicInteger()

        val outcomes = withTimeout(30.seconds) {
            (1..RESUMERS).map { process() }.map { store ->
                async(Dispatchers.Default) {
                    runCatching { run(store) }.also {
                        if (finished.incrementAndGet() == RESUMERS - 1) release.complete(Unit)
                    }
                }
            }.awaitAll()
        }

        assertEquals(1, desk.bookings.get())
        val done = outcomes.mapNotNull { it.getOrNull() }.single()
        assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(done).result.text)
        outcomes.mapNotNull { it.exceptionOrNull() }.forEach { assertIs<ExecutionConflictException>(it) }
    }

    @Test
    fun `two processes that both found the approval valid are separated by the versioned step start`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        // An earlier process stopped once the run was at work again, so both go straight to the start.
        process().loadRun(RUN)!!.run.let { process().saveRun(RUN, RunStatus.Running, it.state, it.version) }
        val arrived = AtomicInteger()
        val bothArrived = CompletableDeferred<Unit>()
        val startedFrom = CopyOnWriteArrayList<Long>()
        fun meetingAtStepStart(own: JdbcExecutionStore) = object : ExecutionStore by own {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                startedFrom += expectedVersion
                if (arrived.incrementAndGet() == 2) bothArrived.complete(Unit)
                bothArrived.await()
                return own.startStep(runId, step, intent, expectedVersion)
            }
        }

        val outcomes = withTimeout(30.seconds) {
            listOf(meetingAtStepStart(process()), meetingAtStepStart(process())).map { racing ->
                async(Dispatchers.Default) { runCatching { run(racing) } }
            }.awaitAll()
        }

        assertEquals(1, startedFrom.toSet().size, "the processes did not try to start the step from the same version")
        assertEquals(1, desk.bookings.get())
        val done = outcomes.mapNotNull { it.getOrNull() }.single()
        assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(done).result.text)
        val loser = assertIs<ExecutionConflictException>(outcomes.mapNotNull { it.exceptionOrNull() }.single())
        assertEquals(ExecutionConflictReason.StaleVersion, loser.reason)
    }

    @Test
    fun `a denial saved by one process stays final in a later process with a permissive policy`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        process().decideApproval(RUN, waiting.approval.approvalId, approved = false, decidedBy = "manager-bob")
        val recorded = assertIs<ApprovalCall.Done>(run(process()))

        val later = desk.agent(FakeModel.ofSteps(), clock, permissive = true).runScope(process(), RUN, "alice") { book(quote) }

        val done = assertIs<ApprovalCall.Done>(later)
        assertEquals(ToolCallOutcome.Rejected, done.result.outcome)
        assertEquals(recorded.result.text, done.result.text)
        assertEquals(listOf(waiting.approval.approvalId), process().loadRun(RUN)!!.approvals.map { it.approvalId })
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approver racing the quote expiry loses and the resumed run asks again`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        clock.set(quote.expiresAt)

        val late = assertFailsWith<ExecutionConflictException> {
            process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        }
        val resumed = run(process(), quote = Quote("quote-7@2", 250, at("13:00")))

        assertEquals(ExecutionConflictReason.ApprovalExpired, late.reason)
        assertIs<ApprovalCall.Waiting>(resumed)
        assertNotEquals(waiting.approval.approvalId, resumed.approval.approvalId)
        assertEquals("quote-7@2", resumed.approval.binding.domainVersion)
        assertEquals(ApprovalState.Expired, process().loadApproval(RUN, waiting.approval.approvalId)!!.state)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approval granted before expiry is not used by a process resuming after it`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        clock.set(at("11:59"))
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        clock.set(quote.expiresAt)

        val resumed = run(process(), quote = Quote("quote-7@2", 240, at("13:00")))

        assertIs<ApprovalCall.Waiting>(resumed)
        assertNotEquals(waiting.approval.approvalId, resumed.approval.approvalId)
        assertNull(process().loadRun(RUN)!!.stepRecord(BOOK), "the booking step was started on an expired approval")
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `the application's own run state is never read or changed and its saves keep the approval`(): Unit = runBlocking {
        val cart = buildJsonObject { put("cart", "c-9") }
        process().saveRun(RUN, RunStatus.Running, cart, RunSnapshot.NO_VERSION)

        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        assertEquals(cart, process().loadRun(RUN)!!.run.state)
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        val decided = process().loadRun(RUN)!!
        val own = JsonArray(listOf(JsonPrimitive("packed")))
        process().saveRun(RUN, decided.run.status, own, decided.run.version)
        val resumed = run(process())

        val done = assertIs<ApprovalCall.Done>(resumed)
        assertEquals("booked hotel-1 for 240", done.result.text)
        val stored = process().loadRun(RUN)!!
        assertEquals(own, stored.run.state)
        assertEquals(listOf(waiting.approval.approvalId), stored.approvals.map { it.approvalId })
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `authority revoked while waiting blocks the approved booking in the resuming process`(): Unit = runBlocking {
        val waiting = run(process(), FakeModel.ofSteps(planHotel))
        assertIs<ApprovalCall.Waiting>(waiting)
        process().decideApproval(RUN, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
        desk.mayBook["alice"] = false

        val resumed = run(process())

        val done = assertIs<ApprovalCall.Done>(resumed)
        assertEquals(ToolCallOutcome.Rejected, done.result.outcome)
        assertTrue("booking authority revoked" in done.result.text, done.result.text)
        assertNull(process().loadRun(RUN)!!.stepRecord(BOOK), "a rejected call was recorded as the booking step")
        assertEquals(0, desk.bookings.get())
    }

    private companion object {
        const val RUN = "booking-jdbc"
        const val RESUMERS = 2
    }
}

private class TestClock(private var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    @Synchronized
    override fun instant(): Instant = now

    @Synchronized
    fun set(instant: Instant) {
        now = instant
    }
}

@Serializable
private data class HotelSearch(val city: String)

@Serializable
private data class BookingRequest(val hotel: String, val price: Int)

private class Quote(val version: String, val price: Int, val expiresAt: Instant)

private val BOOK = StepKey("book", 1)

private val planHotel = FakeStep.toolCall("create_booking", buildJsonObject { put("hotel", "hotel-1") })

private fun at(time: String): Instant = Instant.parse("2026-01-05T${time}:00Z")

private class Desk {
    val searches = AtomicInteger()
    val bookings = AtomicInteger()
    val keys = CopyOnWriteArrayList<String>()
    val mayBook = ConcurrentHashMap(mapOf("alice" to true))

    @Volatile
    var hold: CompletableDeferred<Unit>? = null

    fun agent(chatModel: ChatModel, wallClock: Clock, permissive: Boolean = false): Agent<String> = createAgent<String> {
        model = chatModel
        clock = wallClock
        throwOnToolError = permissive
        tools {
            readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                searches.incrementAndGet()
                "hotel-1"
            }
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, principal ->
                    if (permissive || mayBook[principal] == true) ToolDecision.Allow else ToolDecision.Deny("booking authority revoked")
                },
                repeat = WriteRepeat.NewWrite,
            ) { request, _, key ->
                hold?.await()
                bookings.incrementAndGet()
                keys += key
                "booked ${request.hotel} for ${request.price}"
            }
        }
    }
}

private suspend fun KaitRunScope<String>.book(quote: Quote): ApprovalCall {
    val hotel = durableStep<String>("search", 1, boundTo = "search") {
        tools.call(ToolCall("search", "search_hotels", buildJsonObject { put("city", "Lisbon") }), step = 0, index = 0).text
    }
    val plan = durableStep<JsonObject>("plan", 1, boundTo = "plan") {
        model.complete(ModelPortRequest(listOf(Message.User("Book $hotel at the quoted price."))).withTools(tools.tools))
            .message.toolCalls.single().arguments
    }
    return callAfterApproval(
        id = BOOK.id,
        version = BOOK.version,
        toolName = "create_booking",
        arguments = buildJsonObject {
            put("hotel", plan.getValue("hotel").jsonPrimitive.content)
            put("price", JsonPrimitive(quote.price))
        },
        principal = "alice",
        tenant = "acme",
        domainVersion = quote.version,
        expiresAt = quote.expiresAt,
    )
}
