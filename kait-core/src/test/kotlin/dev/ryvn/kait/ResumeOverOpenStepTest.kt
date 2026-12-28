@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A turn that went on after a write whose outcome is unknown and stopped with KAIT-E126: a resume asks no model until
 * that write is reconciled, and the model then reads what was reconciled.
 */
class ResumeOverOpenStepTest {
    @Serializable
    private data class Order(val id: String)

    private val order = buildJsonObject { put("id", "o-7") }
    private val owner = TurnOwner("ana", "acme")
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val pay = StepKey("tool-call:0:0", 0)
    private val paid = CopyOnWriteArrayList<String>()
    private val requests = CopyOnWriteArrayList<ModelRequest>()

    /** Pays, then reads the balance, then answers; a payment ends with what [pays] throws, and [hooks] run around it all. */
    private fun billing(
        hooks: List<AgentMiddleware<Unit>> = emptyList(),
        answers: () -> String = { "done" },
        pays: (Order) -> String = { throw IOException("The answer was lost.") },
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            requests += request
            val call = listOf("pay", "balance").getOrNull(request.messages.count { it is Message.ToolOutput })
            ModelResponse(if (call == null) Message.Assistant(answers()) else Message.Assistant("", listOf(ToolCall("c-$call", call, order))))
        }
        executionStore = store
        maxRetries = 0
        middleware { hooks.forEach(::use) }
        tools {
            writeTool<Order>("pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "pay:${it.id}" }) { it, _, _ ->
                paid += it.id
                pays(it)
            }
            readTool<Order>("balance", "Reads the balance.") { _ -> "12 EUR" }
        }
    }

    private suspend fun assertRefused(name: String, reason: ExecutionConflictReason, runId: String, call: suspend () -> Any?) {
        val asked = requests.size
        val thrown = runCatching { call() }.exceptionOrNull()
        assertIs<ExecutionConflictException>(thrown, "$name: $thrown")
        assertEquals(listOf(reason, pay, runId), listOf(thrown.reason, thrown.step, thrown.runId), name)
        assertEquals(asked, requests.size, "$name asked the model again")
    }

    @Test
    fun `a resume over an unknown write of an earlier model step asks no model, however often it is called`() = runBlocking {
        val stopped = runCatching { billing().start("Pay", Unit, "r1", owner = null) }.exceptionOrNull()
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(stopped, "$stopped").reason)
        assertEquals(3, requests.size)

        assertRefused("while its owner may run", ExecutionConflictReason.StepRunning, "r1") { billing().resume("r1", Unit, owner = null) }
        clock.set(at("23:00"))
        repeat(2) { assertRefused("resume $it", ExecutionConflictReason.StepOutcomeUnknown, "r1") { billing().resume("r1", Unit, owner = null) } }
        assertEquals(listOf("o-7"), paid)
    }

    @Test
    fun `once the write is reconciled the resumed model reads what was reconciled`() = runBlocking {
        for (landed in listOf(true, false)) {
            val runId = "landed-$landed"
            paid.clear()
            runCatching { billing().start("Pay", Unit, runId, owner = null) }
            if (!landed) clock.passWriteLeases()
            if (landed) store.reconcileCompleted(runId, pay, "Paid, receipt 9.") else store.reconcileFailed(runId, pay, "The bank has no such payment.")

            val done = assertIs<Turn.Completed>(billing().resume(runId, Unit, owner = null))

            val expected = listOf("c-pay", if (landed) "Paid, receipt 9." else "The bank has no such payment.", !landed, "pay")
            for (messages in listOf(requests.last().messages, done.result.messages)) {
                val told = messages.filterIsInstance<Message.ToolOutput>().first()
                assertEquals(expected, listOf(told.toolCallId, told.text, told.isError, told.toolName), runId)
            }
            assertEquals("12 EUR", (requests.last().messages.last() as Message.ToolOutput).text, runId)
            assertEquals(listOf("o-7"), paid, "$runId: the write is never run again")
        }
    }

    /** Replaces the text of every error a tool returned. */
    private val rewording = object : AgentMiddleware<Unit> {
        override suspend fun beforeModel(state: AgentState, context: Unit): AgentState = state.withMessages(
            state.messages.map { if (it is Message.ToolOutput && it.isError) it.withText("Ask the desk.") else it },
        )
    }

    private fun toldOfPay(messages: List<Message>): List<Any?> =
        messages.filterIsInstance<Message.ToolOutput>().first().let { listOf(it.toolCallId, it.text, it.isError) }

    @Test
    fun `a reconciled write is read as recorded though the text the model was told names no key of the step`() = runBlocking {
        val ownKey = { _: Order -> throw UnknownToolOutcomeException("pay", "bank-ref-31") }
        val lost = { _: Order -> throw IOException("The answer was lost.") }
        for ((case, setup) in mapOf("a key of its own" to (emptyList<AgentMiddleware<Unit>>() to ownKey), "a hook" to (listOf(rewording) to lost))) {
            for (modelFails in listOf(false, true)) for (landed in listOf(true, false)) {
                val runId = "$case-$modelFails-$landed"
                val (hooks, pays) = setup
                var fails = modelFails
                val answers = { if (fails) throw ProviderException(503, "The provider is down.").also { fails = false } else "done" }
                val stopped = runCatching { billing(hooks, answers, pays).start("Pay", Unit, runId, owner = null) }.exceptionOrNull()
                assertTrue(stopped != null, runId)
                assertTrue("pay:o-7" !in toldOfPay(requests.last().messages).toString(), "$runId: ${requests.last().messages}")
                if (!landed) clock.passWriteLeases()
                if (landed) store.reconcileCompleted(runId, pay, "Paid, receipt 9.") else store.reconcileFailed(runId, pay, "No such payment.")

                val done = assertIs<Turn.Completed>(billing(answers = answers, pays = pays).resume(runId, Unit, owner = null), runId)

                val expected = listOf("c-pay", if (landed) "Paid, receipt 9." else "No such payment.", !landed)
                assertEquals(expected, toldOfPay(requests.last().messages), runId)
                assertEquals(expected, toldOfPay(done.result.messages), runId)
            }
        }
    }

    /** Words an error result as version 0.3 told a model of an unknown write, under an id that no call of the turn has. */
    private val as03 = object : AgentMiddleware<Unit> {
        override suspend fun beforeModel(state: AgentState, context: Unit): AgentState = state.withMessages(
            state.messages.map {
                if (it !is Message.ToolOutput || !it.isError) return@map it
                Message.ToolOutput("c-other", "Error: KAIT-E123: Tool 'pay' outcome is unknown for intent 'pay:o-7'.", isError = true, toolName = "pay")
            },
        )
    }

    @Test
    fun `a turn that keeps the words of an earlier version finds the reconciled write by the key in them`() = runBlocking {
        runCatching { billing(listOf(as03)).start("Pay", Unit, "r1", owner = null) }
        store.reconcileCompleted("r1", pay, "Paid, receipt 9.")

        assertIs<Turn.Completed>(billing().resume("r1", Unit, owner = null))

        assertEquals(listOf("c-other", "Paid, receipt 9.", false), toldOfPay(requests.last().messages))
    }

    @Test
    fun `each of two writes of one reply is read as its own step was reconciled`() = runBlocking {
        val calls = listOf("o-7", "o-8").map { ToolCall("c-$it", "pay", buildJsonObject { put("id", it) }) }
        fun agent() = createAgent<Unit> {
            model = FakeModel { request ->
                requests += request
                val next = when (request.messages.count { it is Message.ToolOutput }) {
                    0 -> Message.Assistant("", calls)
                    2 -> Message.Assistant("", listOf(ToolCall("c-balance", "balance", order)))
                    else -> Message.Assistant("done")
                }
                ModelResponse(next)
            }
            executionStore = store
            maxRetries = 0
            tools {
                writeTool<Order>("pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "pay:${it.id}" }) { _, _, _ ->
                    throw UnknownToolOutcomeException("pay", "bank-ref-31")
                }
                readTool<Order>("balance", "Reads the balance.") { _ -> "12 EUR" }
            }
        }
        runCatching { agent().start("Pay both", Unit, "r1", owner = null) }
        store.reconcileCompleted("r1", pay, "Paid, receipt 9.")
        clock.passWriteLeases()
        store.reconcileFailed("r1", StepKey("tool-call:0:1", 0), "No such payment.")

        assertIs<Turn.Completed>(agent().resume("r1", Unit, owner = null))

        val told = requests.last().messages.filterIsInstance<Message.ToolOutput>().map { listOf(it.toolCallId, it.text, it.isError) }
        assertEquals(
            listOf(listOf("c-o-7", "Paid, receipt 9.", false), listOf("c-o-8", "No such payment.", true), listOf("c-balance", "12 EUR", false)),
            told,
        )
    }

    /** Runs a reply of two calls without ids, `pay` and then [second], whose end is lost and reconciled as failed; each is read as it ended. */
    private suspend fun assertReadsItsOwnEnd(second: String) {
        val calls = listOf("pay" to "o-7", second to "o-8").map { (tool, id) -> ToolCall("", tool, buildJsonObject { put("id", id) }) }
        fun agent() = createAgent<Unit> {
            model = FakeModel { request ->
                requests += request
                val next = when (request.messages.count { it is Message.ToolOutput }) {
                    0 -> Message.Assistant("", calls)
                    2 -> Message.Assistant("", listOf(ToolCall("", "balance", order)))
                    else -> Message.Assistant("done")
                }
                ModelResponse(next)
            }
            executionStore = store
            maxRetries = 0
            tools {
                for (name in listOf("pay", "email")) {
                    writeTool<Order>(name, "Runs $name.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "$name:${it.id}" }) { it, _, _ ->
                        if (it.id == "o-7") "Paid, receipt 9." else throw IOException("The answer was lost.")
                    }
                }
                readTool<Order>("balance", "Reads the balance.") { _ -> "12 EUR" }
            }
        }
        runCatching { agent().start("Do both", Unit, "r1", owner = null) }
        clock.passWriteLeases()
        store.reconcileFailed("r1", StepKey("tool-call:0:1", 0), "It never arrived.")

        assertIs<Turn.Completed>(agent().resume("r1", Unit, owner = null))

        val told = requests.last().messages.filterIsInstance<Message.ToolOutput>().map { listOf(it.toolName, it.text, it.isError) }
        assertEquals(
            listOf(listOf("pay", "Paid, receipt 9.", false), listOf(second, "It never arrived.", true), listOf("balance", "12 EUR", false)),
            told,
        )
    }

    @Test
    fun `two writes of one reply to one tool without call ids are each read as their own step ended`() = runBlocking {
        assertReadsItsOwnEnd(second = "pay")
    }

    @Test
    fun `two writes of one reply to two tools without call ids are each read as their own step ended`() = runBlocking {
        assertReadsItsOwnEnd(second = "email")
    }

    @Test
    fun `what a hook made of a write that is known to have failed stays as the hook left it`() = runBlocking {
        var fails = true
        val answers = { if (fails) throw ProviderException(503, "The provider is down.").also { fails = false } else "done" }
        val declined = { _: Order -> throw ToolException("pay", "Card 4111 declined.") }
        runCatching { billing(listOf(rewording), answers, declined).start("Pay", Unit, "r1", owner = null) }

        assertIs<Turn.Completed>(billing(answers = answers, pays = declined).resume("r1", Unit, owner = null))

        assertEquals(listOf("c-pay", "Ask the desk.", true), toldOfPay(requests.last().messages))
    }

    @Test
    fun `a delegation whose child went on after an unknown write asks the child's model nothing on a resume`(): Unit = runBlocking {
        val parentRequests = CopyOnWriteArrayList<ModelRequest>()
        val desk = createAgent<Unit> {
            model = FakeModel { request ->
                parentRequests += request
                val told = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
                ModelResponse(
                    if (told == null) {
                        Message.Assistant("", listOf(ToolCall("d1", "billing", buildJsonObject { put("message", "pay o-7") })))
                    } else {
                        Message.Assistant("told: ${told.text}")
                    },
                )
            }
            executionStore = store
            maxRetries = 0
            childAgent("billing", billing(), "Pays orders.") { _, _ -> ToolDecision.Allow }
        }
        val stopped = runCatching { desk.start("Pay", Unit, "p1", owner = owner) }.exceptionOrNull()
        val childId = assertIs<ExecutionConflictException>(stopped, "$stopped").runId
        assertTrue(childId != "p1", childId)

        clock.set(at("23:00"))
        repeat(2) { assertRefused("resume $it", ExecutionConflictReason.StepOutcomeUnknown, childId) { desk.resume("p1", Unit, owner) } }

        store.withRunLease(childId) { store.reconcileCompleted(childId, pay, "Paid, receipt 9.") }
        assertEquals("told: done", assertIs<Turn.Completed>(desk.resume("p1", Unit, owner)).result.text)
        assertEquals("Paid, receipt 9.", (requests.last().messages.first { it is Message.ToolOutput } as Message.ToolOutput).text)
        assertEquals(1, parentRequests.count { request -> request.messages.none { it is Message.ToolOutput } })
    }
}
