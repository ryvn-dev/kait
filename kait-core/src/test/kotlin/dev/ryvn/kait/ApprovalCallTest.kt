@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ApprovalCallTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = BookingDesk()
    private val alice = Traveller("alice", "bearer-1")
    private val quote = HotelQuote("quote-7@1", 240, at("12:00"))

    private suspend fun process(store: ExecutionStore = this.store, traveller: Traveller = alice, quote: HotelQuote = this.quote) =
        desk.agent(FakeModel.ofSteps(planHotel()), clock).runScope(store, RUN, traveller) { bookHotel(traveller, quote) }

    private suspend fun waitingApproval(): ApprovalRecord = assertIs<ApprovalCall.Waiting>(process()).approval

    @Test
    fun `a call the gate denies is rejected and no approval is requested`() = runTest {
        desk.mayBook["alice"] = false

        val call = process()

        assertIs<ApprovalCall.Done>(call)
        assertEquals(ToolCallOutcome.Rejected, call.result.outcome)
        assertTrue(store.loadRun(RUN)!!.approvals.isEmpty())
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `a pending approval keeps the run waiting on the same approval`() = runTest {
        val pending = waitingApproval()

        val again = process()

        assertIs<ApprovalCall.Waiting>(again)
        assertEquals(pending.approvalId, again.approval.approvalId)
        assertEquals(1, store.loadRun(RUN)!!.approvals.size)
        assertEquals(RunStatus.Waiting, store.loadRun(RUN)!!.run.status)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approved read has its end recorded, and is read back instead of run again`() = runTest {
        for (throws in listOf(false, true)) for (fails in listOf(false, true)) {
            val runId = "read-$throws-$fails"
            val reads = AtomicInteger()
            val agent = createAgent<Unit> {
                model = FakeModel.ofSteps()
                throwOnToolError = throws
                tools {
                    readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                        reads.incrementAndGet()
                        if (fails) throw ToolException("search_hotels", "no such city")
                        "hotel-1"
                    }
                }
            }
            suspend fun search(): ApprovalCall = agent.runScope(store, runId, Unit) {
                callAfterApproval(
                    "search", 1, "search_hotels", buildJsonObject { put("city", "Lisbon") }, "alice", "acme", "v1", at("12:00"),
                )
            }
            val waiting = assertIs<ApprovalCall.Waiting>(search())
            store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")

            runCatching { search() }
            val step = store.loadRun(runId)!!.steps.single()
            val again = assertIs<ApprovalCall.Done>(search()).result

            assertTrue(if (fails) step is StepRecord.Failed else step is StepRecord.Completed, "$runId: $step")
            assertEquals(if (fails) ToolCallOutcome.Failed else ToolCallOutcome.Completed, again.outcome, runId)
            assertEquals(1, reads.get(), runId)
        }
    }

    @Test
    fun `an approved read whose middleware throws after it ran has its end recorded, and is read back`() = runTest {
        val ends = mapOf<String, () -> String>(
            "returns" to { "hotel-1" },
            "fails" to { throw ToolException("search_hotels", "no such city") },
            "refuses" to { throw ToolDeniedException("search_hotels", "not your city") },
        )
        for ((end, ended) in ends) for (refused in listOf(false, true)) {
            val runId = "$end-$refused"
            val outcome = if (end == "refuses" && refused) "Rejected" else "Failed"
            val reads = AtomicInteger()
            val agent = createAgent<Unit> {
                model = FakeModel.ofSteps()
                tools {
                    readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                        reads.incrementAndGet()
                        ended()
                    }
                }
                middleware {
                    wrapToolCall { request, handler ->
                        handler(request)
                        throw if (refused) LimitExceededException("too many calls") else IllegalStateException("the audit log is full")
                    }
                }
            }
            suspend fun search(): ApprovalCall = agent.runScope(store, runId, Unit) {
                callAfterApproval(
                    "search", 1, "search_hotels", buildJsonObject { put("city", "Lisbon") }, "alice", "acme", "v1", at("12:00"),
                )
            }
            val waiting = assertIs<ApprovalCall.Waiting>(search())
            store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")

            val thrown = runCatching { search() }.exceptionOrNull()
            if (refused) assertIs<LimitExceededException>(thrown, runId) else assertEquals("the audit log is full", assertIs<IllegalStateException>(thrown, runId).message)
            val step = store.loadRun(runId)!!.steps.single()
            val recorded = store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }
                .last { it["kind"] == JsonPrimitive("tool.moved") }["outcome"]!!.jsonPrimitive.content
            val again = assertIs<ApprovalCall.Done>(search()).result

            assertIs<StepRecord.Failed>(step, runId)
            assertEquals(listOf(outcome, outcome), listOf(recorded, again.outcome.name), runId)
            assertTrue(again.isError, runId)
            assertEquals(1, reads.get(), runId)
        }
    }

    @Test
    fun `a denied approval is final and the run sees the denial on every resume`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "manager-bob")

        val denied = process()
        val again = process(quote = HotelQuote("quote-7@2", 200, at("13:00")))

        assertIs<ApprovalCall.Done>(denied)
        assertEquals(ToolCallOutcome.Rejected, denied.result.outcome)
        assertTrue(denied.result.text.endsWith("was denied") && "manager-bob" !in denied.result.text, denied.result.text)
        assertIs<ApprovalCall.Done>(again)
        assertEquals(denied.result.text, again.result.text)
        assertIs<StepRecord.Failed>(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(1, store.loadRun(RUN)!!.approvals.size)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `a resume for another principal does not use the approval given for the first one`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        desk.mayBook["bob"] = true

        val asBob = process(traveller = Traveller("bob", "bearer-2"))

        assertIs<ApprovalCall.Waiting>(asBob)
        assertNotEquals(pending.approvalId, asBob.approval.approvalId)
        assertEquals("bob", asBob.approval.binding.principal)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `the approved call runs once with an idempotency key that is stable across processes`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")

        val booked = process()

        assertIs<ApprovalCall.Done>(booked)
        val step = assertIs<StepRecord.Completed>(store.loadRun(RUN)!!.stepRecord(BOOK))
        val intent = step.intent!!.jsonObject
        assertEquals(listOf("$RUN:book@1"), desk.keys.toList())
        assertEquals("$RUN:book@1", intent.text("idempotencyKey"))
        assertEquals(pending.approvalId, intent.text("approvalId"))
        assertEquals(RunStatus.Running, store.loadRun(RUN)!!.run.status)
    }

    @Test
    fun `a crash after the tool ran and before its result was saved is an unknown outcome on resume`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        val crashing = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                throw IllegalStateException("process stopped")
        }

        assertFailsWith<IllegalStateException> { process(store = crashing) }
        val running = assertFailsWith<ExecutionConflictException> { process() }
        assertEquals(ExecutionConflictReason.StepRunning, running.reason)
        clock.set(at("11:03"))
        val unknown = assertFailsWith<ExecutionConflictException> { process() }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals(RunOutcome.UnknownOutcome, unknown.outcome)
        assertIs<StepRecord.Started>(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `an unknown outcome the application confirmed and recorded is returned on resume`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        val crashing = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                throw IllegalStateException("process stopped")
        }
        assertFailsWith<IllegalStateException> { process(store = crashing) }

        val stored = store.loadRun(RUN)!!
        store.completeStep(RUN, BOOK, JsonPrimitive("hotel confirmed booking for key $RUN:book@1"), stored.run.version)
        val resumed = process()

        val done = assertIs<ApprovalCall.Done>(resumed)
        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals("hotel confirmed booking for key $RUN:book@1", done.result.text)
        assertEquals(1, desk.bookings.get())
    }

    @Test
    fun `a crash between saving the run as waiting and recording the approval requests one approval on resume`() = runTest {
        val failing = object : ExecutionStore by store {
            override suspend fun requestApproval(
                runId: String,
                approvalId: String,
                binding: ApprovalBinding,
                expiresAt: Instant,
                expectedVersion: Long,
            ): Long = throw IllegalStateException("process stopped")
        }

        assertFailsWith<IllegalStateException> { process(store = failing) }
        val waiting = process()
        val again = process()

        assertIs<ApprovalCall.Waiting>(waiting)
        assertIs<ApprovalCall.Waiting>(again)
        assertEquals(listOf(waiting.approval.approvalId), store.loadRun(RUN)!!.approvals.map { it.approvalId })
        assertEquals(waiting.approval.approvalId, again.approval.approvalId)
    }

    @Test
    fun `an approval decided at its expiry is refused and the resumed run asks again`() = runTest {
        val pending = waitingApproval()
        clock.set(quote.expiresAt)

        val decision = assertFailsWith<ExecutionConflictException> {
            store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        }
        val resumed = process(quote = HotelQuote("quote-7@2", 240, at("13:00")))

        assertEquals(ExecutionConflictReason.ApprovalExpired, decision.reason)
        assertIs<ApprovalCall.Waiting>(resumed)
        assertNotEquals(pending.approvalId, resumed.approval.approvalId)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an approval granted just before expiry is not used after it`() = runTest {
        val pending = waitingApproval()
        clock.set(quote.expiresAt.minusMillis(1))
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        clock.set(quote.expiresAt)

        val resumed = process(quote = HotelQuote("quote-7@1", 240, at("13:00")))

        assertIs<ApprovalCall.Waiting>(resumed)
        assertNotEquals(pending.approvalId, resumed.approval.approvalId)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `resuming with the stored expiry after the approval expired is a coded conflict`() = runTest {
        val pending = waitingApproval()
        clock.set(quote.expiresAt)

        val whilePending = assertFailsWith<ExecutionConflictException> { process() }

        assertEquals("KAIT-E126", whilePending.code)
        assertEquals(ExecutionConflictReason.ApprovalExpired, whilePending.reason)
        assertEquals(pending.approvalId, whilePending.approvalId)
        assertEquals(RunOutcome.Rejected, whilePending.outcome)
        assertEquals(1, store.loadRun(RUN)!!.approvals.size)
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `resuming an approved call after its approval expired is a coded conflict`() = runTest {
        val pending = waitingApproval()
        clock.set(quote.expiresAt.minusMillis(1))
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        clock.set(quote.expiresAt.plusSeconds(60))

        val refusal = assertFailsWith<ExecutionConflictException> { process() }

        assertEquals(ExecutionConflictReason.ApprovalExpired, refusal.reason)
        assertEquals(pending.approvalId, refusal.approvalId)
        assertNull(store.loadRun(RUN)!!.stepRecord(BOOK))
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `an expiry already passed is refused before anything is written`() = runTest {
        clock.set(at("12:30"))

        val refusal = assertFailsWith<IllegalArgumentException> { process() }

        assertTrue("expiresAt" in refusal.message!!, refusal.message)
        assertTrue(store.loadRun(RUN)!!.approvals.isEmpty())
        assertEquals(RunStatus.Running, store.loadRun(RUN)!!.run.status)
    }

    @Test
    fun `two resumers racing on one approved run book once`() = runBlocking {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        val release = CompletableDeferred<Unit>()
        desk.hold = release
        val finished = AtomicInteger()

        val outcomes = withTimeout(30.seconds) {
            withContext(Dispatchers.Default) {
                (1..RESUMERS).map {
                    async {
                        runCatching { process() }.also {
                            if (finished.incrementAndGet() == RESUMERS - 1) release.complete(Unit)
                        }
                    }
                }.awaitAll()
            }
        }

        assertEquals(1, desk.bookings.get())
        val done = outcomes.mapNotNull { it.getOrNull() }.single()
        assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(done).result.text)
        outcomes.mapNotNull { it.exceptionOrNull() }.forEach { assertIs<ExecutionConflictException>(it) }
    }

    @Test
    fun `a run whose approval is still pending rests again after a scope that made a new step in it`() = runTest {
        val pending = waitingApproval()

        val still = desk.agent(FakeModel.ofSteps(), clock).runScope(store, RUN, alice) {
            durableStep<BookingRequest>("weather", 1, boundTo = "weather") { BookingRequest("sunny", 1) }
            bookHotel(alice, quote)
        }

        assertEquals(pending.approvalId, assertIs<ApprovalCall.Waiting>(still).approval.approvalId)
        assertEquals(RunStatus.Waiting, store.loadRun(RUN)!!.run.status)
    }

    @Test
    fun `two resumers that both found the approval valid are separated by the versioned step start`() = runBlocking {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = true, decidedBy = "manager-bob")
        // An earlier resumer stopped once the run was at work again, so both go straight to the start.
        store.loadRun(RUN)!!.run.let { store.saveRun(RUN, RunStatus.Running, it.state, it.version) }
        val arrived = AtomicInteger()
        val bothArrived = CompletableDeferred<Unit>()
        val startedFrom = CopyOnWriteArrayList<Long>()
        fun meetingAtStepStart() = object : ExecutionStore by store {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                startedFrom += expectedVersion
                if (arrived.incrementAndGet() == 2) bothArrived.complete(Unit)
                bothArrived.await()
                return store.startStep(runId, step, intent, expectedVersion)
            }
        }

        val outcomes = withTimeout(30.seconds) {
            withContext(Dispatchers.Default) {
                listOf(meetingAtStepStart(), meetingAtStepStart()).map { racing ->
                    async { runCatching { process(store = racing) } }
                }.awaitAll()
            }
        }

        assertEquals(2, startedFrom.size)
        assertEquals(1, startedFrom.toSet().size, "the resumers did not try to start the step from the same version")
        assertEquals(1, desk.bookings.get())
        val done = outcomes.mapNotNull { it.getOrNull() }.single()
        assertEquals("booked hotel-1 for 240", assertIs<ApprovalCall.Done>(done).result.text)
        val loser = assertIs<ExecutionConflictException>(outcomes.mapNotNull { it.exceptionOrNull() }.single())
        assertEquals(ExecutionConflictReason.StaleVersion, loser.reason)
        val intent = store.loadRun(RUN)!!.steps.single { it.step == BOOK }.intent!!.jsonObject
        assertEquals(pending.approvalId, intent.getValue("approvalId").jsonPrimitive.content)
    }

    @Test
    fun `a denial stays final after it was saved and the policy and defaults changed`() = runTest {
        val pending = waitingApproval()
        store.decideApproval(RUN, pending.approvalId, approved = false, decidedBy = "manager-bob")
        val recorded = assertIs<ApprovalCall.Done>(process())

        desk.mayBook["alice"] = true
        val afterChange = desk.agent(FakeModel.ofSteps(), clock, permissive = true).runScope(store, RUN, alice) {
            bookHotel(alice, quote)
        }

        val done = assertIs<ApprovalCall.Done>(afterChange)
        assertEquals(ToolCallOutcome.Rejected, done.result.outcome)
        assertEquals(recorded.result.text, done.result.text)
        assertTrue(done.result.text.endsWith("was denied") && "manager-bob" !in done.result.text, done.result.text)
        assertEquals(listOf(pending.approvalId), store.loadRun(RUN)!!.approvals.map { it.approvalId })
        assertEquals(0, desk.bookings.get())
    }

    @Test
    fun `a scope without an execution store cannot call after approval`() = runTest {
        val agent = createAgent { model = FakeModel.ofSteps() }

        val failure = assertFailsWith<KaitConfigurationException> {
            agent.runScope {
                callAfterApproval(
                    "book", 1, "create_booking", bookingArguments("hotel-1", 240),
                    principal = "alice", tenant = "acme", domainVersion = "quote-7@1", expiresAt = at("12:00"),
                )
            }
        }

        assertEquals("KAIT-E210", failure.code)
    }

    private fun kotlinx.serialization.json.JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private companion object {
        const val RUN = "booking-2"
        const val RESUMERS = 4
    }
}
