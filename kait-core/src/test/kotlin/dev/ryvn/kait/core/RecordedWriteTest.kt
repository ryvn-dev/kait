@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.records.RecordedWritesOnAStore
import dev.ryvn.kait.records.Refunds
import dev.ryvn.kait.runScope as agentScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class InMemoryRecordedWritesTest : RecordedWritesOnAStore() {
    override fun newStorage(clock: Clock): Storage = InMemoryExecutionStore(clock = clock).let { store -> Storage { store } }
}

/** What [recordedWrite] and `runScope` do at their edges: searches, limits of time, a store that fails, and work around them. */
class RecordedWriteTest {
    private val store = InMemoryExecutionStore()
    private val system = CountingSystem()

    private suspend fun search(find: (CountingSystem) -> (suspend (String) -> String?)?, budget: Int = 1000) =
        verifyWrites(createStore = { InMemoryExecutionStore(clock = it) }, app = { Refunds(store, system, find(system)) }, budget = budget) {
            call("refund") { it.refund("42") }
            call("refund again") { it.refund("42") }
            call("another refund") { it.refund("43") }
            recover { it.recover() }
        }

    @Test
    fun `a search finds no history that writes twice, drops a write or reports one wrongly`() = runTest {
        search({ system -> { key -> system.find(key) } })
    }

    @Test
    fun `without a find an open write stays reported, and a search finds nothing either`() = runTest {
        search({ null }, budget = 300)
    }

    @Test
    fun `a find that answers wrongly is found by the search`() = runTest {
        val found = assertFailsWith<AssertionError> { search({ { "receipt" } }) }
        assertTrue("refund" in found.message!!, found.message)
    }

    @Test
    fun `blank ids and a timeout that is not positive are refused in plain words`() = runTest {
        fun of(block: suspend () -> Any?): suspend () -> String = { assertFailsWith<IllegalArgumentException> { block() }.message!! }
        val runId = of { store.recordedWrite(" ", "refund", "42") { "x" } }()
        assertTrue("blank runId" in runId && "the id of the business operation, such as \"refund-42\"" in runId, runId)
        val id = of { store.recordedWrite("refund-42", "", "42") { "x" } }()
        assertTrue("blank id" in id && "Name the work, such as \"refund\"" in id, id)
        assertTrue("2.minutes" in of { store.recordedWrite("refund-42", "refund", "42", timeout = 0.seconds) { "x" } }())
        assertTrue("blank runId" in of { store.runScope("") { } }())
    }

    @Test
    fun `a write that does not answer in time is asked for, and unknown when nobody knows it`() = runTest {
        val open = store.recordedWrite<String>("refund-42", "refund", "42", timeout = 5.seconds, find = { system.find(it) }) { awaitCancellation() }
        assertEquals(UnknownWhy.NothingFound, assertIs<WriteOutcome.Unknown>(open).why)
        val silent = store.recordedWrite("refund-42", "refund", "42", timeout = 5.seconds, find = { awaitCancellation() }) { "x" }
        assertEquals(UnknownWhy.CheckFailed("The other system did not answer the question within 5s."), assertIs<WriteOutcome.Unknown>(silent).why)
    }

    @Test
    fun `a cancelled call throws its cancellation, and the next one asks`() = runTest {
        val inside = CompletableDeferred<Unit>()
        var thrown: Throwable? = null
        val call = launch {
            try {
                store.recordedWrite<String>("refund-42", "refund", "42", find = { error("asked while cancelled") }) {
                    system.act(it, "receipt")
                    inside.complete(Unit)
                    awaitCancellation()
                }
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        inside.await()
        call.cancel()
        call.join()
        assertIs<CancellationException>(thrown)
        assertEquals(WriteOutcome.Done("receipt", repeated = true), store.recordedWrite("refund-42", "refund", "42", find = { system.find(it) }) { "x" })
    }

    @Test
    fun `a store that fails before the write throws, and one that fails after it leaves the outcome unknown`() = runTest {
        val before = FaultyStore(InMemoryExecutionStore())
        before.fail(StorePoint.StepStart)
        assertFailsWith<StoreConnectionException> { before.recordedWrite("refund-42", "refund", "42") { system.act(it) } }
        assertEquals(emptyList(), system.calls)

        val after = FaultyStore(InMemoryExecutionStore())
        after.failEvery(StorePoint.StepEnd)
        assertFailed("The other system knows the write, and the store did not record it: ", after) { system.act(it, "receipt") }

        val inner = InMemoryExecutionStore()
        val down = object : ExecutionStore by inner {
            override suspend fun loadRun(runId: String): StoredRun? =
                if (system.calls.size == 2) throw StoreConnectionException(runId, null, "The connection is gone.", IOException()) else inner.loadRun(runId)
        }
        assertFailed("The other system was not asked, because the store failed: ", down) { system.act(it); throw IOException("reset") }
    }

    private suspend fun assertFailed(message: String, store: ExecutionStore, write: suspend (String) -> String) {
        val outcome = store.recordedWrite("refund-42", "refund", "42", find = { system.find(it) }, block = write)
        val why = assertIs<UnknownWhy.CheckFailed>(assertIs<WriteOutcome.Unknown>(outcome).why)
        assertTrue(why.message.startsWith(message), why.message)
    }

    @Test
    fun `an unknown write inside a step leaves that step open, and one that find settles does not`() = runTest {
        val lost: suspend (String, (suspend (String) -> String?)?) -> WriteOutcome<String> = { run, find ->
            store.recordedWrite(run, "refund", "42", find = find) { system.act(it, "receipt"); throw IOException("reset") }
        }
        val open = assertFailsWith<UnknownToolOutcomeException> {
            store.runScope("order-1") { durableStep<String>("outer", 1, boundTo = "42") { lost("refund-1", null).toString() } }
        }
        assertEquals("refund-1:refund@1", open.intentId)
        val settled = store.runScope("order-2") { durableStep<String>("outer", 1, boundTo = "42") { lost("refund-2") { system.find(it) }.toString() } }
        assertEquals("Done(value=receipt, repeated=false)", settled)
        val landed = assertFailsWith<UnknownToolOutcomeException> {
            store.runScope("order-3") {
                durableStep<String>("outer", 1, boundTo = "42") {
                    lost("refund-3") { system.find(it) }
                    throw ToolException("outer", "The rest was not needed.")
                }
            }
        }
        assertTrue("after its write tool 'refund' completed" in landed.message!!, landed.message)
    }

    @Test
    fun `no write runs in a read step`() = runTest {
        val agent = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("refund", """{"order":"42"}"""), FakeStep.reply("Refunded."))
            tools {
                writeTool<Order>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> order.order }) { _, _, key ->
                    system.act(key)
                }
            }
        }
        val inside = mutableListOf<suspend StoreRunScope.() -> Any?>(
            { store.recordedWrite("refund-42", "refund", "42") { system.act(it) } },
            { durableStep<String>("inner", 1, boundTo = "42") { system.act("inner") } },
            { agent.invoke("Refund 42.") },
        )
        inside.forEachIndexed { number, write ->
            val refused = assertFailsWith<KaitConfigurationException> {
                store.runScope("order-$number") { readStep<String>("reading", 1, boundTo = "42") { write().toString() } }
            }
            assertEquals("KAIT-E146", refused.code)
        }
        assertEquals(emptyList(), system.calls)
    }

    @Test
    fun `a write in the run of an open run scope is refused with what to do`() = runTest {
        val refused = store.runScope("order-42") { store.recordedWrite("order-42", "refund", "42") { system.act(it) } }
        val reason = assertIs<WriteOutcome.NotDone>(refused).reason
        assertTrue("open as a run scope around this call" in reason && "durableStep of that scope" in reason && "\"order-42-refund\"" in reason, reason)
        assertNull(store.loadRun("order-42"))
    }

    @Test
    fun `the time limit of a run scope is its own, and one inside bounds a part of it`() = runTest {
        assertFailsWith<KaitTimeoutException> { store.runScope("order-1", timeout = 1.seconds) { awaitCancellation() } }
        val part = store.runScope("order-2") {
            assertFailsWith<KaitTimeoutException> { withDeadline(1.seconds) { awaitCancellation() } }
            durableStep<String>("after", 1, boundTo = "42") { "ran" }
        }
        assertEquals("ran", part)
    }

    @Test
    fun `a run without an agent records that it has no tools, and a store without leases is asked for none`() = runTest {
        store.recordedWrite("refund-42", "refund", "42") { "receipt" }
        val used = store.runConfigurations("refund-42").single()!!
        assertEquals(JsonPrimitive("kait.steps-only"), used["kind"])
        assertEquals(JsonArray(emptyList()), used["tools"])
        assertEquals(JsonPrimitive("InMemoryExecutionStore"), used["stores"]!!.jsonObject["execution"])

        val plain = object : ExecutionStore by InMemoryExecutionStore() {}
        assertEquals(WriteOutcome.Done("receipt", false), plain.recordedWrite("refund-42", "refund", "42") { "receipt" })
        val inside = CompletableDeferred<Unit>()
        val first = launch { plain.recordedWrite<String>("refund-43", "refund", "43") { inside.complete(Unit); awaitCancellation() } }
        inside.await()
        assertEquals(UnknownWhy.StillRunning, assertIs<WriteOutcome.Unknown>(plain.recordedWrite("refund-43", "refund", "43", find = { "x" }) { "x" }).why)
        first.cancel()
        first.join()
        assertEquals(WriteOutcome.Done("found", true), plain.recordedWrite("refund-43", "refund", "43", find = { "found" }) { "x" })
    }

    @Test
    fun `a run that an agent scope made without a lease can be gone on with here`() = runTest {
        val agent = createAgent { model = FakeModel.ofSteps() }
        agent.agentScope(store, "order-42") { durableStep<String>("charge", 1, boundTo = "42") { "charged" } }
        val read = store.runScope("order-42") {
            durableStep<String>("charge", 1, boundTo = "42") { error("made again") } + ", " + durableStep<String>("ship", 1, boundTo = "42") { "shipped" }
        }
        assertEquals("charged, shipped", read)
        assertFailsWith<ExecutionConflictException> { store.withRunLease("order-42") { } }
    }

    @Serializable
    data class Order(val order: String)
}
