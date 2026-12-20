package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.Message
import dev.ryvn.kait.RepeatIsNewWrite
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RejectedTurnHistoryTest {

    private val city = buildJsonObject { put("city", "A") }

    private val order = buildJsonObject {
        put("storeId", "s1")
        put("requestId", "r1")
    }

    private fun tripOn(word: String): suspend (String) -> GuardrailResult = { text ->
        if (word in text) GuardrailResult.Tripwire("contains $word") else GuardrailResult.Pass
    }

    private fun assertProviderAcceptable(messages: List<Message>) {
        val open = mutableSetOf<String>()
        var previous: Message? = null
        for (message in messages) {
            when (message) {
                is Message.Assistant -> {
                    assertTrue(open.isEmpty(), "assistant message before every tool call was answered: $messages")
                    open += message.toolCalls.map { it.id }
                }
                is Message.ToolOutput ->
                    assertTrue(open.remove(message.toolCallId), "tool result without its tool call: $messages")
                is Message.User -> {
                    assertTrue(open.isEmpty(), "user message before every tool call was answered: $messages")
                    assertFalse(previous is Message.User, "unanswered user message: $messages")
                }
                is Message.System -> Unit
            }
            previous = message
        }
        assertTrue(open.isEmpty(), "tool calls without results: $messages")
    }

    private fun assertCompleteTurns(saved: List<Message>) {
        assertProviderAcceptable(saved)
        val last = saved.last()
        assertIs<Message.Assistant>(last, "saved history ends inside a turn: $saved")
        assertTrue(last.toolCalls.isEmpty(), "saved history ends with an unanswered tool call: $saved")
    }

    private suspend fun assertNextTurnLoads(
        agent: SimpleAgent,
        model: FakeModel,
        store: InMemoryCheckpointer,
        before: List<Message>,
    ) {
        agent.invoke("next", conversationId = "t1")
        val sent = model.requests.last().messages
        assertEquals(before + Message.User("next"), sent)
        assertProviderAcceptable(sent)
        assertCompleteTurns(store.load("t1"))
    }

    @Test
    fun `an input guardrail rejection leaves saved history as it was before the turn`() = runTest {
        val store = InMemoryCheckpointer()
        val model = FakeModel.scripted("Hi.", "Fine.")
        val agent = createAgent {
            this.model = model
            checkpointer = store
            middleware { use(inputGuardrailMiddleware("input", tripOn("password"))) }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        assertFailsWith<GuardrailTripwireException> { agent.invoke("my password is x", conversationId = "t1") }
        assertEquals(before, store.load("t1"))
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `an output guardrail rejection leaves saved history as it was before the turn`() = runTest {
        val store = InMemoryCheckpointer()
        val model = FakeModel.scripted("Hi.", "the secret plan", "Fine.")
        val agent = createAgent {
            this.model = model
            checkpointer = store
            middleware { use(outputGuardrailMiddleware("output", tripOn("secret"))) }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        assertFailsWith<GuardrailTripwireException> { agent.invoke("plan?", conversationId = "t1") }
        assertEquals(before, store.load("t1"))
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `an output guardrail rejection after a read tool ran leaves saved history as it was before the turn`() = runTest {
        val store = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.reply("Hi."),
            FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "c1"),
            FakeStep.reply("the secret is out"),
            FakeStep.reply("Fine."),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = store
            tools { readTool<CityInput>("lookup", "Lookup") { "sunny" } }
            middleware { use(outputGuardrailMiddleware("output", tripOn("secret"))) }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        assertFailsWith<GuardrailTripwireException> { agent.invoke("weather?", conversationId = "t1") }
        assertEquals(before, store.load("t1"))
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `an approval denied mid-turn with throwOnToolError leaves saved history as it was before the turn`() = runTest {
        val store = InMemoryCheckpointer()
        var executions = 0
        val model = FakeModel.ofSteps(
            FakeStep.reply("Hi."),
            FakeStep.ToolCallStep(name = "book", arguments = order, id = "c1"),
            FakeStep.reply("Fine."),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = store
            throwOnToolError = true
            tools {
                writeTool<CreateOrder>("book", "Book", allow = { _, _ -> ToolDecision.Deny("needs approval") }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    executions++
                    "booked"
                }
            }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        assertFailsWith<ToolDeniedException> { agent.invoke("book it", conversationId = "t1") }
        assertEquals(0, executions)
        assertEquals(before, store.load("t1"))
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `an approval denied after an earlier write ran leaves saved history as it was before the turn`() = runTest {
        val store = InMemoryCheckpointer()
        val executed = mutableListOf<String>()
        val model = FakeModel.ofSteps(
            FakeStep.reply("Hi."),
            FakeStep.ToolCallStep(name = "book", arguments = order, id = "c1"),
            FakeStep.ToolCallStep(name = "charge", arguments = order, id = "c2"),
            FakeStep.reply("Fine."),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = store
            throwOnToolError = true
            tools {
                writeTool<CreateOrder>("book", "Book", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    executed += "book"
                    "booked"
                }
                writeTool<CreateOrder>("charge", "Charge", allow = { _, _ -> ToolDecision.Deny("needs approval") }, idempotencyKey = RepeatIsNewWrite) { _, _, _ ->
                    executed += "charge"
                    "charged"
                }
            }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        assertFailsWith<ToolDeniedException> { agent.invoke("book and pay", conversationId = "t1") }
        assertEquals(listOf("book"), executed)
        assertEquals(before, store.load("t1"))
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `an output guardrail rejection after a write ran leaves history as before and reports the write to run-end hooks, listeners and the stream`() = runTest {
        val store = InMemoryCheckpointer()
        val seenAtRunEnd = mutableListOf<Pair<RunEnd, List<Message>>>()
        val listened = mutableListOf<ToolCallRecord>()
        val model = FakeModel.ofSteps(
            FakeStep.reply("Hi."),
            FakeStep.ToolCallStep(name = "book", arguments = order, id = "c1"),
            FakeStep.reply("booked, the secret code is 42"),
            FakeStep.reply("Fine."),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = store
            tools {
                writeTool<CreateOrder>("book", "Book", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = RepeatIsNewWrite) { _, _, _ -> "booked" }
            }
            middleware {
                use(
                    listenerMiddleware(object : AgentListener<Unit> {
                        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                            listened += call
                        }
                    }),
                )
                use(outputGuardrailMiddleware("output", tripOn("secret")))
                afterAgent { state, end, _ ->
                    seenAtRunEnd += end to state.messages
                    state
                }
            }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = store.load("t1")
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<GuardrailTripwireException> {
            agent.stream("book it", conversationId = "t1").toList(events)
        }
        assertEquals(before, store.load("t1"))
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("c1", finished.id)
        assertFalse(finished.isError)
        val (end, messages) = seenAtRunEnd.last()
        assertIs<RunEnd.Failed>(end)
        assertIs<GuardrailTripwireException>(end.error)
        assertTrue(Message.ToolOutput("c1", "booked", toolName = "book") in messages, "the completed write is visible at run end: $messages")
        val record = listened.single()
        assertEquals("c1", record.toolCallId)
        assertFalse(record.isError)
        assertNextTurnLoads(agent, model, store, before)
    }

    @Test
    fun `a denial fed back to the model is saved as one complete turn`() = runTest {
        val store = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "book", arguments = order, id = "c1"),
            FakeStep.reply("I could not book it."),
            FakeStep.reply("Fine."),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = store
            tools {
                writeTool<CreateOrder>("book", "Book", allow = { _, _ -> ToolDecision.Deny("needs approval") }, idempotencyKey = RepeatIsNewWrite) { _, _, _ -> "booked" }
            }
        }
        agent.invoke("book it", conversationId = "t1")
        val saved = store.load("t1")
        assertCompleteTurns(saved)
        val denial = saved.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(denial.isError)
        assertNextTurnLoads(agent, model, store, saved)
    }
}
