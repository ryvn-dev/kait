@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ChildCharge
import dev.ryvn.kait.core.ChildReceipt
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.TurnCheckpoint
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a parent's model, its caller and its record learn of the writes of a child that did not finish its task. */
class ChildUnsettledWritesTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val step = StepKey("tool-call:0:0", 0)
    private val shop = Shop()
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)

    private fun parent(over: ExecutionStore = store, configure: AgentBuilder<Customer>.() -> Unit = {}) =
        shop.parent(over, shop.child(over), configure = configure)

    /** A parent over a middle agent over the agent that reserves. */
    private fun root() = shop.parent(store, shop.parent(store, shop.child(store)))

    private fun rejectedAfterTheWrite() {
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(400, "secret provider text") }
    }

    private suspend fun status(runId: String): RunStatus? = store.loadRun(runId)?.run?.status

    private suspend fun summary(runId: String): JsonObject = store.runRecord(runId)["summary"]!!.jsonObject

    private fun JsonObject.next(): String = this["next"]!!.jsonPrimitive.content

    private suspend fun childWrites(runId: String): List<List<String>> =
        store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }.filter { it["kind"] == JsonPrimitive("child.write") }
            .map { event -> listOf("childRun", "tool", "childStep", "outcome").map { event[it]!!.jsonPrimitive.content } }

    private fun output(turn: Turn): Message.ToolOutput =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>().last()

    private fun assertTold(text: String) {
        assertTrue("took effect: 'reserve'" in text, text)
        assertTrue("outcome of the task as a whole is unknown" in text, text)
        assertTrue("nothing more of it will run" !in text, text)
        for (secret in listOf("secret", "lamp", child, "alice")) assertTrue(secret !in text, text)
    }

    @Test
    fun `a child that failed after its write took effect is answered as unknown, with the write named`() = runBlocking {
        rejectedAfterTheWrite()

        val events = parent().streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()

        val finished = events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single { it.name == "stock" }
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        val read = output(events.last() as Turn)
        assertTrue(read.isError)
        assertTold(read.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a child that failed before any write stays a plain failure`() = runBlocking {
        shop.onChildModel = { throw ProviderException(400, "bad request") }

        val events = parent().streamTurn("Reserve", alice, "r1", owner = aliceOwner).toList()

        val finished = events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single { it.name == "stock" }
        assertEquals(ToolCallOutcome.Failed, finished.outcome)
        assertTrue("nothing more of it will run" in output(events.last() as Turn).text)
        assertEquals(emptyList(), childWrites("r1"))
    }

    @Test
    fun `a child whose write said nothing took effect and that then failed stays a plain failure`() = runBlocking {
        var tried = false
        shop.onReserve = {
            tried = true
            throw ToolException("reserve", "out of stock")
        }
        shop.onChildModel = { if (tried) throw ProviderException(400, "bad request") }

        val read = output(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        assertTrue("nothing more of it will run" in read.text, read.text)
        assertEquals(emptyList(), childWrites("r1"))
    }

    @Test
    fun `a child whose write its handler refused and that then failed stays a plain failure`() = runBlocking {
        var tried = false
        shop.onReserve = {
            tried = true
            throw ToolDeniedException("reserve", "not this lamp")
        }
        shop.onChildModel = { if (tried) throw ProviderException(400, "bad request") }

        val read = output(parent().start("Reserve", alice, "r1", owner = aliceOwner))

        assertTrue("nothing more of it will run" in read.text, read.text)
        assertEquals(emptyList(), childWrites("r1"))
    }

    @Test
    fun `a write its handler refused is Rejected in the parent's record when the child is resumed`() = runBlocking {
        var tried = false
        shop.onReserve = {
            tried = true
            throw ToolDeniedException("reserve", "not this lamp")
        }
        shop.onChildModel = { if (tried) throw ProviderException(503, "unavailable") }
        assertFailsWith<ProviderException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        shop.onChildModel = {}

        assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))

        assertEquals(listOf(listOf(child, "reserve", step.id, "Rejected")), childWrites("r1"))
    }

    @Test
    fun `an unknown write keeps both runs, and a child that fails once it is reconciled is answered with it`() = runBlocking {
        shop.onReserve = { throw IOException("connection reset") }
        var entered = false
        shop.onChildModel = { if (entered) throw ProviderException(400, "bad request") else entered = true }

        val open = assertFailsWith<ExecutionConflictException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown to child, open.reason to open.runId)
        assertEquals(listOf(RunStatus.Running, RunStatus.Running), listOf(status("r1"), status(child)))
        clock.set(at("12:00"))
        store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
        assertTold(output(parent().resume("r1", alice, aliceOwner)).text)
    }

    @Test
    fun `a write two agents down is named to the root when the agent between them fails`() = runBlocking {
        // The grandchild answers in one case and fails in the other; the middle agent's own model then fails.
        for (grandchildFails in listOf(true, false)) {
            val shop = Shop()
            val store = InMemoryExecutionStore()
            shop.onChildModel = { if (grandchildFails && shop.reserved.isNotEmpty()) throw ProviderException(400, "bad request") }
            var read = ""
            val middle = FakeModel { request ->
                request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()?.let {
                    read = it.text
                    throw ProviderException(400, "bad request")
                }
                callsWithUsage(Usage(1, 1), delegate("m1"))
            }
            val root = shop.parent(store, shop.parent(store, shop.child(store), model = middle))

            val told = output(root.start("Reserve", alice, "r1", owner = aliceOwner)).text

            if (grandchildFails) assertTold(read) else assertEquals("reserved the lamp", read)
            assertTold(told)
        }
    }

    @Test
    fun `a parent that throws tool errors throws the unknown outcome and stays open`() = runBlocking {
        rejectedAfterTheWrite()
        val strict = { parent { throwOnToolError = true } }

        repeat(2) { attempt ->
            val thrown = assertFailsWith<UnknownToolOutcomeException> {
                if (attempt == 0) strict().start("Reserve", alice, "r1", owner = aliceOwner) else strict().resume("r1", alice, aliceOwner)
            }
            assertTold(thrown.message!!)
            assertEquals(RunStatus.Running, status("r1"))
        }
        assertEquals(listOf("lamp"), shop.reserved)
        // The caller decides: the write is known, and running the turn again reads the same.
        assertEquals("inspect", summary("r1").next())
        assertEquals(listOf(listOf(child, "reserve", step.id, "Completed")), childWrites("r1"))
    }

    @Test
    fun `a parent that stopped after an unknown delegation reads the same on a resume and counts the child once`() = runBlocking {
        rejectedAfterTheWrite()
        val uncut = assertIs<Turn.Completed>(parent().start("Reserve", alice, "uncut", owner = aliceOwner)).result
        shop.reserved.clear()
        var down = true
        shop.onParentModel = { request ->
            if (down && request.messages.any { it is Message.ToolOutput }) throw ProviderException(503, "unavailable")
        }
        assertFailsWith<ProviderException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        val asked = shop.childRequests.get()
        val kept = store.loadRun("r1")!!.run.state.jsonObject
        down = false

        // The call is answered already, so what the parent's own check says now changes nothing.
        val turn = shop.parent(store, shop.child(store), allow = { _, _ -> ToolDecision.Deny("no longer") }).resume("r1", alice, aliceOwner)

        assertEquals("tools", kept["phase"]!!.jsonPrimitive.content)
        assertTold(output(turn).text)
        assertEquals(asked, shop.childRequests.get())
        assertEquals(uncut.usage.inputTokens, assertIs<Turn.Completed>(turn).result.usage.inputTokens)
        assertEquals(uncut.providerAttempts + 1, turn.result.providerAttempts)
    }

    @Test
    fun `a call the parent would refuse on a resume is not asked about again once its child was entered`() = runBlocking {
        // The write's outcome is unknown: neither run ends.
        shop.onReserve = { throw IOException("connection reset") }
        assertFailsWith<ExecutionConflictException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        val refusing = { shop.parent(store, shop.child(store), allow = { _, _ -> ToolDecision.Deny("no longer") }) }

        // While the write's own lease is live its owner may still be running it.
        assertEquals(ExecutionConflictReason.StepRunning, assertFailsWith<ExecutionConflictException> { refusing().resume("r1", alice, aliceOwner) }.reason)
        clock.set(at("12:00"))
        val open = assertFailsWith<ExecutionConflictException> { refusing().resume("r1", alice, aliceOwner) }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown to child, open.reason to open.runId)
        assertEquals(RunStatus.Running, status("r1"))
        assertEquals("reconcile", summary("r1").next())
        // It took effect, and the child goes on from it: the delegation started before the check changed.
        store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
        val read = output(refusing().resume("r1", alice, aliceOwner)).text
        assertTrue("no longer" !in read && "the lamp" in read, read)
        assertEquals("done", summary("r1").next())
    }

    /** [store] as a version that kept no writes in a receipt saved to it. */
    private fun withoutWrites(): RunLeases = object : RunLeases by store {
        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            val receipt = state.jsonObject["receipt"]?.jsonObject
            val older = if (receipt == null) state else JsonObject(state.jsonObject + ("receipt" to JsonObject(receipt - "writes")))
            return store.saveRun(runId, status, older, expectedVersion)
        }
    }

    @Test
    fun `a receipt written without its writes is read, and the writes are taken from the child's steps`() = runBlocking {
        rejectedAfterTheWrite()
        val older = withoutWrites()

        val read = output(parent(older).start("Reserve", alice, "r1", owner = aliceOwner)).text

        assertEquals(null, store.loadRun(child)!!.run.state.jsonObject["receipt"]!!.jsonObject["writes"])
        assertTold(read)

        // Below an agent of its own, too: neither receipt holds the write.
        shop.reserved.clear()
        val middle = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) throw ProviderException(400, "bad request")
            callsWithUsage(Usage(1, 1), delegate("m1"))
        }
        val nested = shop.parent(older, shop.parent(older, shop.child(older), model = middle))
        assertTold(output(nested.start("Reserve", alice, "r2", owner = aliceOwner)).text)
    }

    @Test
    fun `an answer returned over a write that never ended is unknown too`() = runBlocking {
        shop.onReserve = { throw IOException("connection reset") }
        assertFailsWith<ExecutionConflictException> { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        // An earlier version finished such a child with its answer, the step still started.
        val run = store.loadRun(child)!!.run
        val lineage = TurnCheckpoint.decodeTurn(child, run.state).lineage
        val receipt = ChildReceipt(completed = true, "reserved the lamp", null, ChildCharge.NONE)
        store.withRunLease(child) {
            store.saveRun(child, RunStatus.Finished, TurnCheckpoint.finished(aliceOwner, "0".repeat(64), lineage, receipt), run.version)
        }

        val read = output(parent().resume("r1", alice, aliceOwner))

        assertTrue(read.isError)
        assertTrue("reserved the lamp" in read.text && "may have taken effect: 'reserve'" in read.text, read.text)
        assertEquals("reconcile", summary("r1").next())
    }

    @Test
    fun `the parent's record points to the child's unknown write until it is reconciled and the parent resumed`() = runBlocking {
        shop.onReserve = { throw IOException("connection reset") }
        repeat(3) { attempt ->
            assertFailsWith<ExecutionConflictException> {
                if (attempt == 0) parent().start("Reserve", alice, "r1", owner = aliceOwner) else parent().resume("r1", alice, aliceOwner)
            }
            val open = summary("r1")
            assertEquals("incomplete" to "reconcile", open["status"]!!.jsonPrimitive.content to open.next())
            assertEquals(1, open["uncertain"]!!.jsonArray.size)
            val named = open["childWrites"]!!.jsonArray.single().jsonObject
            assertEquals(listOf(child, "reserve", step.id), listOf("runId", "tool", "step").map { named[it]!!.jsonPrimitive.content })
        }
        assertEquals(listOf(listOf(child, "reserve", step.id, "Unknown")), childWrites("r1"))
        clock.set(at("12:00"))
        assertEquals("reconcile", summary(child).next())
        store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }

        // Resumed, the child gets past the write and stops for another reason: nothing is left to reconcile.
        var down = true
        shop.onChildModel = { if (down) throw ProviderException(503, "unavailable") }
        assertFailsWith<ProviderException> { parent().resume("r1", alice, aliceOwner) }
        val later = summary("r1")
        assertEquals(0, later["uncertain"]!!.jsonArray.size)
        assertEquals(null, later["childWrites"])
        assertTrue(later.next() != "reconcile" && later.next() != "done", later.toString())

        down = false
        assertIs<Turn.Completed>(parent().resume("r1", alice, aliceOwner))
        assertEquals("done", summary("r1").next())
        assertTrue("lamp" !in store.runRecord("r1").toString())
    }

    @Test
    fun `a child cancelled in its write is named in its parent's record at once`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        shop.onReserve = {
            entered.complete(Unit)
            awaitCancellation()
        }
        val running = launch { parent().start("Reserve", alice, "r1", owner = aliceOwner) }
        entered.await()
        running.cancelAndJoin()

        assertEquals("reconcile", summary("r1").next())
        assertEquals(listOf(listOf(child, "reserve", step.id, "Unknown")), childWrites("r1"))
    }

    @Test
    fun `an unknown write two agents down is named in every record above it`() = runBlocking {
        shop.onReserve = { throw IOException("connection reset") }
        val grandchild = childRunId(child, 0, 0)

        assertFailsWith<ExecutionConflictException> { root().start("Reserve", alice, "r1", owner = aliceOwner) }

        for (above in listOf("r1", child)) {
            assertEquals("reconcile", summary(above).next(), above)
            assertEquals(listOf(listOf(grandchild, "reserve", step.id, "Unknown")), childWrites(above), above)
        }
        clock.set(at("12:00"))
        store.withRunLease(grandchild) { store.reconcileCompleted(grandchild, step, "the lamp") }
        assertIs<Turn.Completed>(root().resume("r1", alice, aliceOwner))
        for (above in listOf("r1", child)) assertEquals("done", summary(above).next(), above)
    }

    @Test
    fun `the record of a parent whose child failed names the write that took effect`() = runBlocking {
        rejectedAfterTheWrite()

        parent().start("Reserve", alice, "r1", owner = aliceOwner)

        assertEquals(listOf(listOf(child, "reserve", step.id, "Completed")), childWrites("r1"))
        assertEquals("done", summary("r1").next())
    }

    @Test
    fun `a resume adds the child's write that the record missed when the turn stopped after the answer`() = runBlocking {
        rejectedAfterTheWrite()
        var down = true
        val losing = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (down && event["kind"] == JsonPrimitive("child.write")) throw IOException("connection reset")
                store.appendRunEvent(runId, eventId, event)
            }
        }
        assertFailsWith<IOException> { parent(losing).start("Reserve", alice, "r1", owner = aliceOwner) }
        assertEquals(emptyList(), childWrites("r1"))

        down = false
        assertTold(output(parent(losing).resume("r1", alice, aliceOwner)).text)

        assertEquals(listOf(listOf(child, "reserve", step.id, "Completed")), childWrites("r1"))
        assertEquals("done", summary("r1").next())
    }
}
