@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ChildCharge
import dev.ryvn.kait.core.ChildReceipt
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.TurnCheckpoint
import dev.ryvn.kait.core.childRunId
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a parent's model and its caller learn of the writes of a child that did not finish its task. */
class ChildUnsettledWritesTest {
    private val alice = Customer("alice")
    private val child: String = childRunId("r1", 0, 0)
    private val step = StepKey("tool-call:0:0", 0)
    private val shop = Shop()
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)

    private fun parent(over: ExecutionStore = store, configure: AgentBuilder<Customer>.() -> Unit = {}) =
        shop.parent(over, shop.child(over), configure = configure)

    private fun rejectedAfterTheWrite() {
        shop.onChildModel = { if (shop.reserved.isNotEmpty()) throw ProviderException(400, "secret provider text") }
    }

    private suspend fun status(runId: String): RunStatus? = store.loadRun(runId)?.run?.status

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
    fun `a call the parent refuses on a resume does not end over what its child wrote`() = runBlocking {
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
        // It took effect: the refusal says so.
        store.withRunLease(child) { store.reconcileCompleted(child, step, "the lamp") }
        val read = output(refusing().resume("r1", alice, aliceOwner)).text
        assertTrue("no longer" in read, read)
        assertTold(read)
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
            store.saveRun(child, RunStatus.Finished, TurnCheckpoint.finished(aliceOwner, lineage, receipt), run.version)
        }

        val read = output(parent().resume("r1", alice, aliceOwner))

        assertTrue(read.isError)
        assertTrue("reserved the lamp" in read.text && "may have taken effect: 'reserve'" in read.text, read.text)
    }
}
