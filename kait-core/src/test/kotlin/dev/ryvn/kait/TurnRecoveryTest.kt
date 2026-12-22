@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A turn that stopped at its model call or while it saved its history goes on from there, and repeats neither. */
class TurnRecoveryTest {
    private val store = InMemoryExecutionStore()
    private val desk = TurnDesk()
    private val alice = Customer("alice")
    private val hooks = CopyOnWriteArrayList<String>()

    /** Notes each hook call, and changes the prompt in beforeModel, so a repeated hook would show in the request. */
    private val noted = object : AgentMiddleware<Customer> {
        override suspend fun beforeAgent(state: AgentState, context: Customer): AgentState {
            hooks += "beforeAgent"
            return state
        }

        override suspend fun beforeModel(state: AgentState, context: Customer): AgentState {
            hooks += "beforeModel ${state.step}"
            return state.withMessages(state.messages + Message.User("prepared ${hooks.size}"))
        }

        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Customer): AgentState {
            hooks += "afterAgent"
            return state
        }
    }

    private fun phase(runId: String = "r1"): String = runBlocking {
        store.loadRun(runId)!!.run.state.jsonObject.getValue("phase").jsonPrimitive.content
    }

    /** Runs [block] until a hook cancels its job, as a process that stops there. */
    private fun stopped(block: suspend (Job) -> Unit): Unit = runBlocking {
        lateinit var job: Job
        job = launch(start = CoroutineStart.LAZY) { block(job) }
        job.start()
        job.join()
        assertTrue(job.isCancelled, "the turn ran to its end")
    }

    @Test
    fun `a turn whose credentials were refused after its write sends the same messages again and writes once`() = runBlocking {
        for (status in listOf(401, 403)) {
            val runId = "refused-$status"
            desk.ops.clear()
            hooks.clear()
            val requests = CopyOnWriteArrayList<ModelRequest>()
            var rotated = false
            val model = FakeModel { request ->
                requests += request
                when {
                    request.messages.none { it is Message.ToolOutput } -> calls(book("c1"))
                    !rotated -> throw ProviderException(status, "credentials refused")
                    else -> ModelResponse(Message.Assistant("booked"))
                }
            }
            val agent = { desk.agent(model, store, booking = BookingTool.Plain, use = listOf(noted)) }

            val refused = assertFailsWith<ProviderException> { agent().start("Book it", alice, runId, owner = aliceOwner) }
            assertEquals(status, refused.statusCode)
            assertEquals(RunStatus.Running, store.loadRun(runId)!!.run.status)
            assertEquals("model", phase(runId))
            assertEquals(2, requests.size, "a refused request was sent again without new credentials")

            rotated = true
            val turn = assertIs<Turn.Completed>(agent().resume(runId, alice, aliceOwner))

            assertEquals("booked", turn.result.text)
            assertEquals(listOf("book hotel-1"), desk.ops)
            assertEquals(3, requests.size)
            assertEquals(requests[1].messages, requests[2].messages, "the resumed call was prepared again")
            assertEquals(3, turn.result.providerAttempts, "the refused attempt stays counted")
            assertEquals(1, hooks.count { it == "beforeAgent" }, hooks.toString())
            assertEquals(2, hooks.count { it.startsWith("beforeModel") }, hooks.toString())
        }
    }

    @Test
    fun `the attempts of a turn that keeps failing add up over its resumes and reach its limit`() = runBlocking {
        val sent = AtomicInteger()
        val agent = {
            dev.ryvn.kait.core.createAgent<Customer> {
                model = FakeModel { _ ->
                    sent.incrementAndGet()
                    throw ProviderException(401, "credentials refused")
                }
                executionStore = store
                maxRetries = 0
                maxProviderAttempts = 3
            }
        }

        assertFailsWith<ProviderException> { agent().start("go", alice, "r1", owner = aliceOwner) }
        repeat(2) { assertFailsWith<ProviderException> { agent().resume("r1", alice, aliceOwner) } }
        assertFailsWith<LimitExceededException> { agent().resume("r1", alice, aliceOwner) }

        assertEquals(3, sent.get())
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a write whose outcome is unknown when the next model call fails is reconciled before the turn goes on`() = runBlocking {
        val clock = TestClock(at("10:00"))
        val timed = InMemoryExecutionStore(clock = clock)
        desk.hold = CompletableDeferred<Unit>().also { it.completeExceptionally(java.io.IOException("connection reset")) }
        val outputs = CopyOnWriteArrayList<String>()
        var rotated = false
        val model = FakeModel { request ->
            val output = request.messages.filterIsInstance<Message.ToolOutput>().singleOrNull()
            output?.let { outputs += it.text }
            when {
                output == null -> calls(book("c1"))
                !rotated -> throw ProviderException(401, "credentials refused")
                else -> ModelResponse(Message.Assistant("read: ${output.text}"))
            }
        }
        val agent = { desk.agent(model, timed, booking = BookingTool.Plain) }
        val write = StepKey("tool-call:0:0", 0)

        assertFailsWith<ProviderException> { agent().start("Book it", alice, "r1", owner = aliceOwner) }
        assertTrue("KAIT-E123" in outputs.single(), outputs.toString())
        rotated = true
        clock.set(at("12:00"))
        val refused = assertFailsWith<ExecutionConflictException> { agent().resume("r1", alice, aliceOwner) }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, refused.reason)
        assertEquals(1, outputs.size, "the model was asked with the outcome still unknown")

        // The hotel reports that the booking was made.
        val made = buildJsonObject { put("v", 1); put("outcome", "completed"); put("text", "booked hotel-1") }
        timed.completeStep("r1", write, made, timed.loadRun("r1")!!.run.version)
        val turn = assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner))

        assertEquals("read: booked hotel-1", turn.result.text)
        assertEquals(3, turn.result.providerAttempts, "the refused attempt stays counted")
        assertEquals(emptyList(), desk.ops, "the write ran again")
    }

    /** History under compare-and-set that stops the process before or after a save lands. */
    private class CutHistory(private val history: InMemoryConversationStore = InMemoryConversationStore()) : ConversationStore {
        val saves = AtomicInteger()
        var stopBefore: Job? = null
        var stopAfter: Job? = null

        override suspend fun load(conversationId: String): VersionedConversation = history.load(conversationId)

        override suspend fun save(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
            stop(stopBefore)
            val version = history.save(conversationId, messages, expectedVersion)
            saves.incrementAndGet()
            stop(stopAfter)
            return version
        }

        private suspend fun stop(job: Job?) {
            job?.cancel()
            currentCoroutineContext().ensureActive()
        }
    }

    @Test
    fun `a turn stopped before its history was saved saves it once on resume and asks no model again`() {
        val history = CutHistory()
        val script = TurnScript(ModelResponse(Message.Assistant("answer"), Usage(3, 2)))
        val agent = { desk.agent(script.model(), store, checkpointer = ConversationStoreCheckpointer(history), use = listOf(noted)) }

        stopped { job ->
            history.stopBefore = job
            agent().start("Hi", alice, "r1", "t1", aliceOwner)
        }

        assertEquals("committing", phase())
        assertEquals(0, history.saves.get())
        history.stopBefore = null
        val turn = runBlocking { assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner)) }
        assertEquals("answer", turn.result.text)
        assertEquals(3, turn.result.usage.inputTokens)
        assertEquals(1, script.requests.size)
        assertEquals(1, history.saves.get())
        val saved = runBlocking { history.load("t1").messages }
        assertEquals(1, saved.count { it is Message.Assistant && it.text == "answer" }, saved.toString())
        assertEquals(RunStatus.Finished, runBlocking { store.loadRun("r1") }!!.run.status)
    }

    @Test
    fun `a turn stopped after its history was saved is a conflict on resume, never a second save`() {
        val history = CutHistory()
        val script = TurnScript(ModelResponse(Message.Assistant("answer")))
        val agent = { desk.agent(script.model(), store, checkpointer = ConversationStoreCheckpointer(history)) }

        stopped { job ->
            history.stopAfter = job
            agent().start("Hi", alice, "r1", "t1", aliceOwner)
        }

        history.stopAfter = null
        repeat(2) {
            val moved = assertFailsWith<ConversationVersionConflictException> { runBlocking { agent().resume("r1", alice, aliceOwner) } }
            assertEquals("KAIT-E124", moved.code)
        }
        assertEquals(1, history.saves.get())
        assertEquals(1, script.requests.size)
        assertEquals("committing", phase())
    }

    @Test
    fun `a turn stopped among its afterAgent hooks gives its answer in the error and runs no hook again`() {
        val history = CutHistory()
        val script = TurnScript(ModelResponse(Message.Assistant("answer")))
        var down = false
        val watched = WatchedStore(store) { _, _, _ -> if (down) throw IllegalStateException("store down") }
        val dies = object : AgentMiddleware<Customer> {
            override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Customer): AgentState {
                hooks += "afterAgent"
                down = true
                return state
            }
        }
        val agent = { desk.agent(script.model(), watched, checkpointer = ConversationStoreCheckpointer(history), use = listOf(dies)) }

        assertFailsWith<IllegalStateException> { runBlocking { agent().start("Hi", alice, "r1", "t1", aliceOwner) } }

        down = false
        assertEquals("committing", phase())
        val unknown = assertFailsWith<CheckpointException> { runBlocking { agent().resume("r1", alice, aliceOwner) } }
        assertEquals("KAIT-E106", unknown.code)
        assertEquals("answer", unknown.result.text)
        assertFalse(unknown.uncertain, "the history was saved")
        assertEquals(listOf("afterAgent"), hooks)
        assertEquals(1, history.saves.get())
        assertEquals(1, script.requests.size)
    }

    @Test
    fun `a last-writer-wins history that may have been saved is never saved again by a resume`() {
        val script = TurnScript(ModelResponse(Message.Assistant("answer")))
        val saved = LastWriterWinsHistory()
        var stop: Job? = null
        val cut = object : Checkpointer by saved {
            override suspend fun save(conversationId: String, messages: List<Message>) {
                saved.save(conversationId, messages)
                stop?.cancel()
                currentCoroutineContext().ensureActive()
            }
        }
        val agent = { desk.agent(script.model(), store, checkpointer = cut) }

        stopped { job ->
            stop = job
            agent().start("Hi", alice, "r1", "t1", aliceOwner)
        }

        stop = null
        runBlocking { saved.save("t1", listOf(Message.User("another run's turn"))) }
        val unknown = assertFailsWith<CheckpointException> { runBlocking { agent().resume("r1", alice, aliceOwner) } }
        assertTrue(unknown.uncertain)
        assertEquals("answer", unknown.result.text)
        assertEquals(listOf(Message.User("another run's turn")), runBlocking { saved.load("t1") })
    }
}
