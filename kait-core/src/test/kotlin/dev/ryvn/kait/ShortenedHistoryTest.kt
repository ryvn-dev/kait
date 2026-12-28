@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** A run whose history a hook made shorter: it resumes with what is left, and a rejected answer stays out of what it saves. */
class ShortenedHistoryTest {
    private val alice = Customer("alice")
    private val old = List(6) { if (it % 2 == 0) Message.User("question $it") else Message.Assistant("answer $it") }
    private val asked = Message.User("Book it")
    private val feedback = Message.User("Fix it")
    private val done = Message.Assistant("done")
    private val booking =
        listOf(calls(book("c1")).message, Message.ToolOutput("c1", "booked hotel-1 for 200", toolName = "create_booking"))

    private fun draft() = Message.Assistant("DRAFT")

    private class Hooks(
        private val first: (List<Message>) -> List<Message> = { it },
        private val before: (List<Message>) -> List<Message> = { it },
        private val after: (List<Message>) -> List<Message> = { it },
    ) : AgentMiddleware<Customer> {
        override suspend fun beforeAgent(state: AgentState, context: Customer): AgentState = state.changed(first)

        override suspend fun beforeModel(state: AgentState, context: Customer): AgentState = state.changed(before)

        override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: Customer): AgentState {
            if ((state.messages.last() as? Message.Assistant)?.text == "DRAFT") turn.reask("Fix it")
            return state.changed(after)
        }

        private fun AgentState.changed(change: (List<Message>) -> List<Message>): AgentState {
            val changed = change(messages)
            return if (changed === messages) this else withMessages(changed)
        }
    }

    /** One turn over a conversation of its own, each agent built as a new process would. */
    private inner class Booking(val script: TurnScript, val hooks: Hooks) {
        val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
        val conversations = InMemoryConversationStore()
        val desk = TurnDesk()

        fun agent(model: ChatModel = script.model()): Agent<Customer> =
            desk.agent(model, store, checkpointer = ConversationStoreCheckpointer(conversations), use = listOf(hooks))

        /** Starts the turn after [history] and approves the booking it paused for. */
        suspend fun paused(history: List<Message> = old): ApprovalDecision {
            conversations.save("t1", history, VersionedConversation.NO_VERSION)
            val turn = assertIs<Turn.AwaitingApproval>(agent().start("Book it", alice, "r1", "t1", aliceOwner))
            return ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-bob")
        }

        suspend fun resumed(decision: ApprovalDecision): List<Message> {
            val messages = assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner, decision)).result.messages
            assertEquals(messages, saved(), "the conversation is not what the turn returned")
            assertEquals(listOf("book hotel-1"), desk.ops.filter { it != "search" })
            return messages
        }

        suspend fun saved(): List<Message> = conversations.load("t1").messages

        suspend fun state(): JsonObject = store.loadRun("r1")!!.run.state.jsonObject

        suspend fun rewrite(state: JsonObject? = null, change: (MutableMap<String, JsonElement>) -> Unit) {
            val stored = store.loadRun("r1")!!.run
            val fields = (state ?: stored.state.jsonObject).toMutableMap().also(change)
            store.withRunLease("r1") { store.saveRun("r1", stored.status, JsonObject(fields), stored.version) }
        }
    }

    private fun fromLastQuestion(messages: List<Message>): List<Message> =
        messages.drop(messages.indexOfLast { it is Message.User })

    private fun withoutRejected(messages: List<Message>): List<Message> {
        val question = messages.lastIndexOf(asked)
        return messages.filterIndexed { index, message -> index <= question || message != draft() && message != feedback }
    }

    private fun copies(messages: List<Message>): List<Message> = messages.map {
        when (it) {
            is Message.User -> Message.User(it.text)
            is Message.Assistant -> Message.Assistant(it.text, it.toolCalls)
            else -> it
        }
    }

    @Test
    fun `a turn whose history was shortened resumes after its approval with the history it was left with`() = runBlocking {
        for (hooks in listOf(Hooks(first = ::fromLastQuestion), Hooks(before = ::fromLastQuestion))) {
            val turn = Booking(TurnScript(calls(book("c1"))), hooks)

            assertEquals(listOf(asked) + booking + done, turn.resumed(turn.paused()))

            assertEquals(listOf(asked) + booking, turn.script.requests.last().messages)
        }
    }

    @Test
    fun `a turn whose history was shortened and whose model call failed sends the same request again`() = runBlocking {
        val turn = Booking(TurnScript(), Hooks(before = ::fromLastQuestion))
        turn.conversations.save("t1", old, VersionedConversation.NO_VERSION)
        val refused = FakeModel { throw ProviderException(401, "credentials refused") }
        assertFailsWith<ProviderException> { turn.agent(refused).start("Book it", alice, "r1", "t1", aliceOwner) }

        assertIs<Turn.Completed>(turn.agent().resume("r1", alice, aliceOwner))

        assertEquals(listOf<Message>(asked), turn.script.requests.single().messages)
        assertEquals(listOf(asked, done), turn.saved())
    }

    @Test
    fun `a turn shortened before each of its model calls resumes and saves what the last one left`() = runBlocking {
        val turn = Booking(TurnScript(calls(search("s1")), calls(book("c1"))), Hooks(before = { it.takeLast(4) }))

        val messages = turn.resumed(turn.paused())

        assertEquals(listOf(4, 4, 4), turn.script.requests.map { it.messages.size })
        assertEquals(old.takeLast(3) + asked, turn.script.requests.first().messages)
        val searched = listOf(calls(search("s1")).message, Message.ToolOutput("s1", "hotel-1", toolName = "search_hotels"))
        assertEquals(searched + booking, turn.script.requests.last().messages)
        assertEquals(searched + booking + done, messages)
    }

    @Test
    fun `an answer rejected after the history was shortened is not returned or saved by the turn that resumed`() = runBlocking {
        // The turn pauses with as many messages as it had loaded, and with fewer.
        for (loaded in listOf(4, 6)) {
            val turn = Booking(TurnScript(ModelResponse(draft()), calls(book("c1"))), Hooks(before = ::fromLastQuestion))

            assertEquals(listOf(asked) + booking + done, turn.resumed(turn.paused(old.take(loaded))), "$loaded loaded")

            assertEquals(listOf(asked, draft(), feedback) + booking, turn.script.requests.last().messages, "$loaded loaded")
        }
    }

    @Test
    fun `a turn resumes after a hook removed an answer that was rejected`() = runBlocking {
        val turn = Booking(
            TurnScript(ModelResponse(draft()), calls(book("c1"))),
            Hooks(before = ::fromLastQuestion, after = ::withoutRejected),
        )

        assertEquals(listOf(asked) + booking + done, turn.resumed(turn.paused()))

        assertEquals(listOf(asked) + booking, turn.script.requests.last().messages)
    }

    @Test
    fun `an earlier message with the words of a rejected answer stays when that answer goes`() = runBlocking {
        val same = listOf(Message.User("question"), draft(), feedback, Message.Assistant("answer"))
        for (after in listOf<(List<Message>) -> List<Message>>({ it }, ::copies, ::withoutRejected, { copies(withoutRejected(it)) })) {
            val turn = Booking(
                TurnScript(ModelResponse(draft()), calls(book("c1"))),
                Hooks(before = { messages -> messages.dropWhile { it != same.first() } }, after = after),
            )

            assertEquals(same + asked + booking + done, turn.resumed(turn.paused(old + same)))
        }
    }

    @Test
    fun `a run that never paused saves no answer rejected after its history was shortened`() = runBlocking {
        val rejected = listOf(draft(), feedback)
        val hooks = listOf<Pair<(List<Message>) -> List<Message>, List<Message>>>(
            { messages: List<Message> -> messages } to rejected, ::copies to rejected, ::withoutRejected to emptyList(),
        )
        for ((after, stillSent) in hooks) {
            val conversations = InMemoryConversationStore()
            conversations.save("t1", old, VersionedConversation.NO_VERSION)
            val script = TurnScript(ModelResponse(draft()), calls(search("s1")))
            val agent = TurnDesk().agent(
                script.model(), null, checkpointer = ConversationStoreCheckpointer(conversations), booking = BookingTool.Missing,
                use = listOf(Hooks(before = ::fromLastQuestion, after = after)),
            )

            val result = agent.invoke("Book it", alice, "t1")

            val searched = listOf(calls(search("s1")).message, Message.ToolOutput("s1", "hotel-1", toolName = "search_hotels"))
            assertEquals(listOf(asked) + searched + done, result.messages)
            assertEquals(result.messages, conversations.load("t1").messages)
            assertEquals(listOf(asked) + stillSent + searched, script.requests.last().messages)
        }
    }

    @Serializable
    private data class Hotel(val name: String)

    @Test
    fun `a typed run saves no reply it had to repair after its history was shortened`() = runBlocking {
        val conversations = InMemoryConversationStore()
        conversations.save("t1", old, VersionedConversation.NO_VERSION)
        val agent = createAgent<Customer> {
            model = FakeModel.scripted("no hotel", """{"name":"hotel-1"}""")
            checkpointer = ConversationStoreCheckpointer(conversations)
            middleware { use(Hooks(before = ::fromLastQuestion)) }
        }

        assertEquals("hotel-1", agent.invoke<Hotel>("Which one?", alice, "t1").name)

        assertEquals(
            listOf(Message.User("Which one?"), Message.Assistant("""{"name":"hotel-1"}""")), conversations.load("t1").messages,
        )
    }

    @Test
    fun `a turn saved in format 4 goes on, also when its history had been shortened`() = runBlocking {
        for (historySize in listOf(0, 6)) {
            val turn = Booking(TurnScript(ModelResponse(draft()), calls(book("c1"))), Hooks(before = ::fromLastQuestion))
            val decision = turn.paused()
            // Format 4 named the discarded messages by position and kept the size of the history the turn had loaded.
            turn.rewrite {
                it.becomeFormatFive()
                it["kaitTurn"] = JsonPrimitive(4)
                it.remove("messageIds")
                it["discarded"] = JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(2)))
                it["historySize"] = JsonPrimitive(historySize)
            }

            assertEquals(listOf(asked) + booking + done, turn.resumed(decision), "history of $historySize")
        }
    }

    @Test
    fun `message ids that do not fit the messages are one coded error and nothing runs`() = runBlocking {
        val turn = Booking(TurnScript(ModelResponse(draft()), calls(book("c1"))), Hooks())
        val decision = turn.paused()
        val good = turn.state()
        val ids = good.getValue("messageIds").jsonArray
        val damages: List<Pair<String, (MutableMap<String, JsonElement>) -> Unit>> = listOf(
            "no ids" to { it.remove("messageIds") },
            "an id missing" to { it["messageIds"] = JsonArray(ids.drop(1)) },
            "an id twice" to { it["messageIds"] = JsonArray(ids.drop(1) + ids.last()) },
            "a discarded message that is not there" to { it["discarded"] = JsonArray(listOf(JsonPrimitive(99))) },
        )
        for ((what, change) in damages) {
            turn.rewrite(good, change)

            val unreadable = assertFailsWith<KaitException>(what) { turn.agent().resume("r1", alice, aliceOwner, decision) }

            assertEquals("KAIT-E138", unreadable.code, "$what: ${unreadable.message}")
        }
        assertEquals(emptyList(), turn.desk.ops)
    }
}
