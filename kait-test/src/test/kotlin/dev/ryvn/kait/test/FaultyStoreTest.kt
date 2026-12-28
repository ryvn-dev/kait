@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Nested
import java.lang.reflect.Modifier
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Serializable
internal class Booking(val room: String)

/** Books one room for each call the model makes, keyed by the room, and records its turns in [store]. */
internal fun bookingAgent(
    store: ExecutionStore,
    system: CountingSystem,
    use: AgentMiddleware<Unit>? = null,
    model: FakeModel = FakeModel.byRound(bookRooms("101", "102"), FakeStep.reply("Booked both.")),
): SimpleAgent = createAgent {
    this.model = model
    executionStore = store
    use?.let { middleware { use(it) } }
    tools {
        writeTool<Booking>(
            "book_room",
            "Book a room",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, _ -> "room-${booking.room}" },
        ) { booking, _, key -> system.act(key, "booked ${booking.room}") }
    }
}

internal fun bookRooms(vararg rooms: String): FakeStep =
    FakeStep.toolCalls(*rooms.map { FakeStep.toolCall("book_room", """{"room":"$it"}""") }.toTypedArray())

class FaultyStoreTest {
    private val clock = SettableClock(Instant.parse("2026-01-05T09:00:00Z"))
    private val kept = InMemoryExecutionStore(clock = clock)
    private val store = FaultyStore(kept)
    private val system = CountingSystem()
    private val first = StepKey("tool-call:0:0", 0)
    private val second = StepKey("tool-call:0:1", 0)

    /** What a search reads from the intent when a step starts is what Kait says once it throws. */
    @Test
    fun `the lease end read at the start of a step is the one its exception names`() = runTest {
        system.loseNextAnswer()
        val unknown = assertFailsWith<ExecutionConflictException> { bookingAgent(store, system).start("Book", runId = "r1", owner = null) }

        assertEquals(store.changes.first { it.point == StorePoint.StepStart }.until, unknown.leaseUntil)
        assertNotNull(unknown.leaseUntil)
    }

    /** The wrapper loses nothing: the store contract passes over it, leases and records included. */
    @Nested
    inner class PassThrough : ExecutionStoreContract() {
        override fun createStore(clock: Clock): ExecutionStore = FaultyStore(InMemoryExecutionStore(clock = clock))
    }

    @Test
    fun `without a fault a turn runs as on the wrapped store and its changes are listed in order`() = runTest {
        val done = assertIs<Turn.Completed>(bookingAgent(store, system).start("Book", runId = "r1", owner = null))

        assertEquals("Booked both.", done.result.text)
        assertEquals(RunStatus.Finished, kept.loadRun("r1")!!.run.status)
        val changes = store.points.filter { it != StorePoint.RunEvent }
        assertEquals(
            listOf(StorePoint.StepStart, StorePoint.StepEnd, StorePoint.StepStart, StorePoint.StepEnd),
            changes.filter { it == StorePoint.StepStart || it == StorePoint.StepEnd },
        )
        assertEquals(StorePoint.RunSave, changes.first())
        assertEquals(StorePoint.RunFinish, changes.last())
        assertTrue(StorePoint.RunEvent in store.points, "the run's events went past the wrapper")
        assertFalse(store.stopped)
    }

    @Test
    fun `the runs of the wrapped store are listed through the wrapper until it stops`() = runTest {
        bookingAgent(store, system).start("Book", runId = "r1", owner = null)
        assertEquals(listOf("r1"), store.listRuns(limit = 10, idempotencyKey = "room-101").map { it.runId })

        store.stopAt(StorePoint.RunSave)
        assertFailsWith<ProcessStopped> { store.saveRun("r2", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION) }

        assertFailsWith<ProcessStopped> { store.listRuns(limit = 10) }
    }

    @Test
    fun `the whole text of a cut output is read through the wrapper`() = runTest {
        val step = StepKey("search", 1)
        val end = buildJsonObject {
            put("v", 1)
            put("outcome", "completed")
            put("text", "all")
            putJsonObject("full") {
                put("length", 9)
                put("sha256", "hash")
                put("text", "all of it")
            }
        }
        store.completeStep("r1", step, end, store.saveRun("r1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION))

        assertEquals("all of it", store.stepOutput("r1", step))
    }

    @Test
    fun `it has leases, records and stop requests exactly when the wrapped store has them`() {
        val memory = InMemoryExecutionStore()
        val wrapped = listOf(
            object : ExecutionStore by memory {},
            object : RunLeases by memory {},
            object : RunRecords by memory {},
            object : RunStops by memory {},
            object : RunRecords by memory, RunLeases {
                override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = memory.withRunLease(runId, block)
                override suspend fun checkRunLease(runId: String) = memory.checkRunLease(runId)
            },
            object : RunStops by memory, RunLeases {
                override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = memory.withRunLease(runId, block)
                override suspend fun checkRunLease(runId: String) = memory.checkRunLease(runId)
            },
            object : RunRecords by memory, RunStops {
                override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean) =
                    memory.requestStop(runId, by, reason, resumable)
                override suspend fun stopRequest(runId: String) = memory.stopRequest(runId)
            },
            memory,
        )
        fun optional(store: ExecutionStore) = Triple(store is RunLeases, store is RunRecords, store is RunStops)

        assertEquals(8, wrapped.map(::optional).toSet().size)
        for (store in wrapped) assertEquals(optional(store), optional(FaultyStore(store)))
    }

    @Test
    fun `no call of a store goes past the wrapper`() {
        val wrapper = generateSequence<Class<*>>(store.javaClass) { it.superclass }.takeWhile { it != Any::class.java }.toList()
        for (type in listOf(ExecutionStore::class, RunLeases::class, RunRecords::class, RunStops::class)) {
            fun Class<*>.signatures() = declaredMethods.filter { !it.isSynthetic && !Modifier.isStatic(it.modifiers) }
                .map { it.name to it.parameterTypes.toList() }.toSet()
            val forwarded = wrapper.flatMap { it.signatures() }.toSet()
            assertEquals(emptySet(), type.java.signatures() - forwarded, "${type.simpleName} calls that no fault or stop would see")
        }
    }

    @Test
    fun `a stop request goes through the wrapper, until the process stops`() = runTest {
        for (stopsAlone in listOf(false, true)) {
            val memory = InMemoryExecutionStore()
            memory.saveRun("r1", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION)
            val wrapper = FaultyStore(if (stopsAlone) object : RunStops by memory {} else memory)
            val stops = wrapper as RunStops
            assertEquals(stops.requestStop("r1", by = "ada").id, stops.stopRequest("r1")?.id)
            wrapper.stopAt(StorePoint.RunSave)
            assertFailsWith<ProcessStopped> { wrapper.saveRun("r2", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) }
            assertFailsWith<ProcessStopped> { stops.requestStop("r1", by = "ada") }
            assertFailsWith<ProcessStopped> { stops.stopRequest("r1") }
        }
    }

    @Test
    fun `the configurations of a run are read through the wrapper, until the process stops`() = runTest {
        val memory = InMemoryExecutionStore()
        val document = JsonObject(mapOf("schemaVersion" to JsonPrimitive(2)))
        memory.saveRun("r1", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION)
        memory.appendRunEvent("r1", UUID.randomUUID().toString(), configurationUsed(document))
        for (wrapper in listOf(FaultyStore(memory), FaultyStore(object : RunRecords by memory {}))) {
            assertEquals(listOf<JsonObject?>(document), (wrapper as RunRecords).runConfigurations("r1"))
            wrapper.stopAt(StorePoint.RunSave)
            assertFailsWith<ProcessStopped> { wrapper.saveRun("r2", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) }
            assertFailsWith<ProcessStopped> { (wrapper as RunRecords).runConfigurations("r1") }
        }
    }

    private fun configurationUsed(document: JsonObject) = buildJsonObject {
        put("v", 1)
        put("kind", "config.used")
        putJsonObject("data") { put("config", canonicalArgumentsHash(document).removePrefix("sha256:")) }
        putJsonObject("refs") { put("config", document) }
    }

    @Test
    fun `a process that stops before the end of a write leaves it started, and nothing more is stored`() = runTest {
        val ended = mutableListOf<RunEnd>()
        val watching = object : AgentMiddleware<Unit> {
            override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState = state.also { ended += end }
        }
        store.stopAt(StorePoint.StepEnd)

        assertFailsWith<ProcessStopped> { bookingAgent(store, system, watching).start("Book", runId = "r1", owner = null) }

        assertTrue(store.stopped)
        assertEquals(listOf("room-101"), system.effects)
        val left = kept.loadRun("r1")!!
        assertIs<StepRecord.Started>(left.stepRecord(first))
        assertNull(left.stepRecord(second))
        assertEquals(RunStatus.Running, left.run.status)
        assertEquals(emptyList(), ended, "a stopped process ran its afterAgent hook")
        val late = assertFailsWith<ProcessStopped> { store.loadRun("r1") }
        assertTrue("restart { store -> ... }" in late.message.orEmpty() && "tool-call:0:0" in late.message.orEmpty(), late.message)
        assertFailsWith<ProcessStopped> { store.saveRun("r2", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) }
        assertNull(kept.loadRun("r2"))
        store.assertEveryFaultFired()
    }

    @Test
    fun `the restarted process finds the write unknown, settles it with the other system and goes on`() = runTest {
        store.stopAt(StorePoint.StepEnd)
        assertFailsWith<ProcessStopped> { bookingAgent(store, system).start("Book", runId = "r1", owner = null) }

        val done = store.restart { reopened ->
            val agent = bookingAgent(reopened, system)
            val running = assertFailsWith<ExecutionConflictException> { agent.resume("r1", owner = null) }
            assertEquals(ExecutionConflictReason.StepRunning, running.reason)
            clock.advance(Duration.ofMinutes(10))
            val unknown = assertFailsWith<ExecutionConflictException> { agent.resume("r1", owner = null) }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
            reopened.reconcileCompleted("r1", unknown.step!!, system.find("room-101")!!)
            agent.resume("r1", owner = null)
        }

        assertEquals("Booked both.", assertIs<Turn.Completed>(done).result.text)
        system.assertEffects("room-101", 1)
        system.assertEffects("room-102", 1)
    }

    @Test
    fun `a process that stops after a change keeps that change and makes no other`() = runTest {
        store.stopAfter(StorePoint.StepEnd)

        assertFailsWith<ProcessStopped> { bookingAgent(store, system).start("Book", runId = "r1", owner = null) }

        val left = kept.loadRun("r1")!!
        assertIs<StepRecord.Completed>(left.stepRecord(first))
        assertNull(left.stepRecord(second))
        val done = store.restart { bookingAgent(it, system).resume("r1", owner = null) }
        assertIs<Turn.Completed>(done)
        assertEquals(listOf("room-101", "room-102"), system.effects)
    }

    @Test
    fun `nth counts the changes at the point from the call on`() = runTest {
        store.stopAt(StorePoint.StepStart, nth = 2)

        assertFailsWith<ProcessStopped> { bookingAgent(store, system).start("Book", runId = "r1", owner = null) }

        assertEquals(listOf("room-101"), system.effects)
        assertIs<StepRecord.Completed>(kept.loadRun("r1")!!.stepRecord(first))
        assertNull(kept.loadRun("r1")!!.stepRecord(second))
    }

    @Test
    fun `a refused change stores nothing and the process goes on`() = runTest {
        store.refuse(StorePoint.RunFinish)

        val refused = assertFailsWith<ExecutionConflictException> { bookingAgent(store, system).start("Book", runId = "r1", owner = null) }

        assertEquals(ExecutionConflictReason.StaleVersion, refused.reason)
        assertFalse(store.stopped)
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
        assertIs<Turn.Completed>(bookingAgent(store, system).resume("r1", owner = null))
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        system.assertNoDuplicateEffects()
    }

    @Test
    fun `one failed end is repeated by the runtime, and one that always fails leaves the write started`() = runTest {
        store.fail(StorePoint.StepEnd)
        assertIs<Turn.Completed>(bookingAgent(store, system).start("Book", runId = "r1", owner = null))
        assertEquals(3, store.points.count { it == StorePoint.StepEnd })

        store.failEvery(StorePoint.StepEnd)
        assertFailsWith<StoreConnectionException> { bookingAgent(store, system).start("Book", runId = "r2", owner = null) }
        assertIs<StepRecord.Started>(kept.loadRun("r2")!!.stepRecord(first))
        store.assertEveryFaultFired()
    }

    @Test
    fun `a given error is thrown as it is, and a lost answer comes after the change was stored`() = runTest {
        val broken = IllegalStateException("disk full")
        store.fail(StorePoint.RunSave, error = broken)
        assertEquals(broken, assertFailsWith<IllegalStateException> { save("r1") })
        assertNull(kept.loadRun("r1"))

        store.loseAnswer(StorePoint.RunSave)
        assertFailsWith<StoreConnectionException> { save("r1") }
        assertEquals(RunStatus.Running, kept.loadRun("r1")!!.run.status)
    }

    @Test
    fun `faults due at the same change take turns, before one that applies to every change`() = runTest {
        store.refuseEvery(StorePoint.RunSave)
        store.fail(StorePoint.RunSave)
        store.stopAt(StorePoint.RunSave)

        assertFailsWith<StoreConnectionException> { save("r1") }
        assertFailsWith<ProcessStopped> { save("r1") }
        store.restart { reopened -> reopened.saveRun("r1", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) }

        val always = FaultyStore(kept).apply { refuseEvery(StorePoint.RunSave) }
        repeat(2) { assertFailsWith<ExecutionConflictException> { always.saveRun("r2", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) } }
        assertNull(kept.loadRun("r2"))
    }

    @Test
    fun `a stop inside a run lease gives the lease back, and the old process cannot use it again`() = runBlocking {
        val leased = store as RunLeases
        store.stopAfter(StorePoint.RunSave)

        assertFailsWith<ProcessStopped> { leased.withRunLease("r1") { save("r1") } }

        assertFailsWith<ProcessStopped> { leased.withRunLease("r1") { } }
        store.restart { reopened ->
            (reopened as RunLeases).withRunLease("r1") {
                reopened.saveRun("r1", RunStatus.Finished, JsonPrimitive("x"), reopened.loadRun("r1")!!.run.version)
            }
        }
        assertEquals(RunStatus.Finished, kept.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a restart ends the old process even when it had not stopped`() = runTest {
        store.restart { reopened -> reopened.saveRun("r1", RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION) }

        assertTrue(store.stopped)
        assertFailsWith<ProcessStopped> { store.loadRun("r1") }
    }

    @Test
    fun `a fault the run never reached fails the check, and a count below one is refused`() = runTest {
        store.refuse(StorePoint.ApprovalRequest)
        save("r1")

        val missed = assertFailsWith<AssertionError> { store.assertEveryFaultFired() }.message.orEmpty()
        assertTrue("refuse(ApprovalRequest, nth = 1)" in missed && "[RunSave]" in missed, missed)
        assertFailsWith<IllegalArgumentException> { store.stopAt(StorePoint.StepEnd, nth = 0) }
    }

    private suspend fun save(runId: String): Long = store.saveRun(runId, RunStatus.Running, JsonPrimitive("x"), RunSnapshot.NO_VERSION)
}
