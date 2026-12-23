@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A turn that wrote, saved its conversation and could not store its finish: what a later resume and turn do. */
class FailedFinishTest {
    private val storage = InMemoryExecutionStore()
    private val conversations = InMemoryConversationStore()
    private val written = CopyOnWriteArrayList<String>()
    private val requests = CopyOnWriteArrayList<ModelRequest>()
    private val alice = Customer("alice")

    private fun agent(
        store: ExecutionStore,
        checkpointer: Checkpointer = ConversationStoreCheckpointer(conversations),
        hooks: MiddlewareBuilder<Customer>.() -> Unit,
    ): Agent<Customer> = createAgent<Customer> {
        model = FakeModel { request ->
            requests += request
            if (request.messages.last() is Message.ToolOutput) ModelResponse(Message.Assistant("booked")) else calls(book("c${requests.size}"))
        }
        executionStore = store
        this.checkpointer = checkpointer
        tools {
            writeTool<BookingRequest>(
                "create_booking", "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
            ) { request, _, _ ->
                written += request.hotel
                "booked ${request.hotel}"
            }
        }
        middleware(hooks)
    }

    private suspend fun assertResumes(checkpointer: () -> Checkpointer, hooks: MiddlewareBuilder<Customer>.() -> Unit) {
        val down = FaultyStore(storage).apply { fail(StorePoint.RunFinish) }
        assertFailsWith<StoreConnectionException> { agent(down, checkpointer(), hooks).start("Book it", alice, "r1", "t1", aliceOwner) }
        val stops = FaultyStore(storage).apply { stopAt(StorePoint.RunFinish) }
        assertFailsWith<ProcessStopped> { agent(stops, checkpointer(), hooks).resume("r1", alice, aliceOwner) }
        val saved = checkpointer().load("t1")
        assertEquals("booked", (saved.last() as Message.Assistant).text)
        assertEquals(RunStatus.Running, storage.loadRun("r1")!!.run.status)

        val resumed = assertIs<Turn.Completed>(agent(storage, checkpointer(), hooks).resume("r1", alice, aliceOwner))

        assertEquals("booked", resumed.result.text)
        assertEquals(RunStatus.Finished, storage.loadRun("r1")!!.run.status)
        assertEquals(saved, checkpointer().load("t1"), "the resume saved the conversation again")
        assertEquals(2, requests.size, "the resume asked the model")
        assertEquals(listOf("hotel-1"), written)

        assertIs<Turn.Completed>(agent(storage, checkpointer(), hooks).start("Once more", alice, "r2", "t1", aliceOwner))
        assertEquals(2, checkpointer().load("t1").count { it is Message.User })
    }

    @Test
    fun `a turn with an afterModel hook is finished by a resume after its finish was not stored`() = runBlocking {
        assertResumes({ ConversationStoreCheckpointer(conversations) }) { afterModel { state -> state } }
    }

    @Test
    fun `a turn with every hook but afterAgent is finished by a resume after its finish was not stored`() = runBlocking {
        assertResumes({ ConversationStoreCheckpointer(conversations) }) {
            beforeAgent { state -> state }
            beforeAgent { state, _ -> state }
            beforeModel { state -> state }
            beforeModel { state, _ -> state }
            wrapModelCall { request, handler -> handler(request) }
            wrapModelCall { request, _, handler -> handler(request) }
            onToolRejected { _, _ -> }
            onToolRejected { _, _, _ -> }
            wrapToolCall { request, handler -> handler(request) }
            wrapToolCall { request, _, handler -> handler(request) }
            afterModel { state -> state }
            afterModel { state, _ -> state }
        }
    }

    @Test
    fun `a middleware class that says it has no afterAgent hook does not keep its turn from being finished`() = runBlocking {
        assertResumes({ ConversationStoreCheckpointer(conversations) }) {
            use(object : AgentMiddleware<Customer> {
                override val runsAfterAgent: Boolean = false
            })
        }
    }

    @Test
    fun `a turn whose afterAgent hooks ran is not resumed, its error names finishRun, and the conversation goes on`() = runBlocking {
        val hooks: List<MiddlewareBuilder<Customer>.(() -> Unit) -> Unit> = listOf(
            { ran -> afterAgent { state -> state.also { ran() } } },
            { ran -> afterAgent { state, _ -> state.also { ran() } } },
            { ran -> afterAgent { state, _, _ -> state.also { ran() } } },
        )
        for ((index, hook) in hooks.withIndex()) {
            var ran = 0
            val build: MiddlewareBuilder<Customer>.() -> Unit = { hook { ran++ } }
            val run = "r$index"
            val thread = "t$index"
            written.clear()
            val down = FaultyStore(storage).apply { fail(StorePoint.RunFinish) }
            assertFailsWith<StoreConnectionException> { agent(down, hooks = build).start("Book it", alice, run, thread, aliceOwner) }

            repeat(2) {
                val refused = assertFailsWith<CheckpointException> { agent(storage, hooks = build).resume(run, alice, aliceOwner) }
                assertEquals("booked", refused.result.text)
                assertTrue("finishRun" in refused.message!!, refused.message)
            }
            storage.finishRun(run)

            assertEquals(1, ran)
            assertEquals(listOf("hotel-1"), written)
            assertEquals(RunStatus.Finished, storage.loadRun(run)!!.run.status)
            assertIs<Turn.Completed>(agent(storage, hooks = build).start("Once more", alice, "$run-next", thread, aliceOwner))
        }
    }

    @Test
    fun `under a last-writer-wins checkpointer a resume that reads the turn's own messages finishes it`() = runBlocking {
        val history = LastWriterWinsHistory()
        assertResumes({ history }) { afterModel { state -> state } }
    }

    @Test
    fun `under a last-writer-wins checkpointer a conversation that also holds a later turn is not the turn's own`(): Unit = runBlocking {
        val history = LastWriterWinsHistory()
        val hooks: MiddlewareBuilder<Customer>.() -> Unit = { afterModel { state -> state } }
        val down = FaultyStore(storage).apply { fail(StorePoint.RunFinish) }
        assertFailsWith<StoreConnectionException> { agent(down, history, hooks).start("Book it", alice, "r1", "t1", aliceOwner) }
        val own = history.load("t1")
        val later = own + Message.User("And a taxi") + Message.Assistant("ordered")
        history.save("t1", later)

        val refused = assertFailsWith<CheckpointException> { agent(storage, history, hooks).resume("r1", alice, aliceOwner) }

        assertEquals("booked", refused.result.text)
        assertTrue("finishRun" in refused.message!!, refused.message)
        assertEquals(later, history.load("t1"), "the refused resume changed the conversation")
        assertEquals(RunStatus.Running, storage.loadRun("r1")!!.run.status)
        assertEquals(2, requests.size, "the refused resume asked the model")
        assertEquals(listOf("hotel-1"), written)

        history.save("t1", own.dropLast(1))
        assertFailsWith<CheckpointException> { agent(storage, history, hooks).resume("r1", alice, aliceOwner) }
        history.save("t1", own)
        assertIs<Turn.Completed>(agent(storage, history, hooks).resume("r1", alice, aliceOwner))
    }
}
