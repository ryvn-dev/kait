@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** The fault `asked-again` of [verifyWrites]: the scripted model asks once more for a write it just got the result of. */
class AskedAgainTest {
    private enum class Repeat { NewWrite, KeyOfTicket }

    private enum class Second { Allowed, Refused, NeedsPerson }

    @Serializable
    private class Ticket(val id: String)

    /** A help desk whose agent closes a ticket, in a run named after the request, and then may write to the customer. */
    private class HelpDesk(
        private val store: ExecutionStore,
        private val system: CountingSystem,
        private val repeat: Repeat,
        private val second: Second = Second.Allowed,
        private val model: ChatModel = closing(),
        private val sendAgain: Boolean = false,
    ) {
        private val owner = TurnOwner(principal = "desk", tenant = "acme")

        private fun closed() = system.effects.isNotEmpty()

        private val agent = createAgent {
            this.model = this@HelpDesk.model
            executionStore = store
            tools {
                val allow: suspend (Ticket, Unit) -> ToolDecision = { ticket, _ ->
                    if (second == Second.Refused && closed()) ToolDecision.Deny("ticket ${ticket.id} is closed") else ToolDecision.Allow
                }
                val approval = requireApproval<Ticket>(
                    principal = { _, _ -> "desk" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" },
                    expiresIn = 1.hours,
                    onlyWhen = { _, _ -> second == Second.NeedsPerson && closed() },
                )
                when (repeat) {
                    Repeat.NewWrite -> writeTool<Ticket>("close_ticket", "Closes a ticket", allow, WriteRepeat.NewWrite, approval = approval) { _, _, key -> system.act(key, "closed") }
                    Repeat.KeyOfTicket -> writeTool<Ticket>("close_ticket", "Closes a ticket", allow, { ticket, _ -> "close-${ticket.id}" }, approval = approval) { _, _, key -> send(key) }
                }
                writeTool<Ticket>("tell_customer", "Writes to the customer", { _, _ -> ToolDecision.Allow }, { ticket, _ -> "tell-${ticket.id}" }) { _, _, key -> system.act(key, "told") }
            }
        }

        private suspend fun send(key: String): String = try {
            system.act(key, "closed")
        } catch (lost: IOException) {
            if (sendAgain) system.act(key, "closed") else throw lost
        }

        suspend fun close(request: String): String {
            val turn = if (store.loadRun(request) == null) agent.start("Close ticket 7.", runId = request, owner = owner) else agent.resume(request, owner)
            return if (turn is Turn.Completed) turn.result.text else "waits for a person"
        }

        suspend fun approve(request: String): String {
            if (store.loadRun(request)?.run?.status == RunStatus.Finished) return "Closed."
            val asked = agent.pendingApprovals(request, owner).map { ApprovalDecision.approve(it.approvalId, by = "ann") }
            return if (agent.resume(request, owner, *asked.toTypedArray()) is Turn.Completed) "Closed." else "waits for a person"
        }
    }

    private companion object {
        val close = FakeStep.toolCall("close_ticket", """{"id":"7"}""")
        val tell = FakeStep.toolCall("tell_customer", """{"id":"7"}""")
        val done = FakeStep.reply("Closed.")

        fun closing() = FakeModel.byRound(close, done)

        const val FAULT = "asked-again@model#1"
        const val ONCE_MORE = "The model has the result and asks for \"close_ticket\" once more, with the same arguments [$FAULT]."
    }

    private suspend fun search(
        repeat: Repeat,
        keyLifetime: Duration? = null,
        replay: List<String> = emptyList(),
        budget: Int = 1000,
        second: Second = Second.Allowed,
        model: () -> ChatModel = ::closing,
        sendAgain: Boolean = false,
        scenario: WriteScenario<HelpDesk>.() -> Unit = { call("close") { it.close("r1") } },
    ): SearchReport = WriteSearch(
        WriteScenario<HelpDesk>().apply(scenario)
            .plan({ clock -> InMemoryExecutionStore(clock = clock) }, { HelpDesk(store, system, repeat, second, model(), sendAgain) }, keyLifetime),
        replay, budget, seed = 0,
    ).run()

    private fun assertPasses(report: SearchReport, firstLine: String? = null) {
        assertFalse(report.failed, report.text)
        if (firstLine != null) assertEquals(firstLine, report.text.lines().first())
    }

    // ---- What it finds, and the ways out ----

    @Test
    fun `a write declared as new each time is found, and the report names the key as the repair`() = runTest {
        val report = search(Repeat.NewWrite)
        assertTrue(report.failed)
        val lines = report.text.lines()
        assertEquals(
            "verifyWrites found a counterexample. Broken rule: The same business write is not made under two keys. This is a rule of Kait. " +
                "Replay it with replay = listOf(\"$FAULT\")",
            lines[0],
        )
        assertEquals("Found: \"close_ticket\" took effect twice with the same arguments, under the keys \"r1:0:0\", \"r1:1:0\". 2 effects in all, 1 without a fault.", lines[1])
        assertEquals(
            "What to do: The model asked for \"close_ticket\" twice, as a model may. Give \"close_ticket\" an idempotencyKey that is the same for the " +
                "same request: made from the business id, such as the order or invoice, and not from the run, the attempt or a random value. " +
                "Then say in the test for how long the outside system drops a repeated key: keyLifetime = 24.hours. If making this write again " +
                "changes nothing, as setting the same address does, say so in the scenario: repeatable(\"close_ticket\").",
            lines[2],
        )
        assertContains(report.text, ONCE_MORE)
    }

    @Test
    fun `a key of the ticket and its lifetime pass, and the first line says what was played`() = runTest {
        val report = search(Repeat.KeyOfTicket, keyLifetime = 24.hours)
        assertPasses(report, "The model asked as your script says, and once more for each write. Other orders of calls: searchMoves.")
        assertContains(report.text, Regex("\n  [0-9]+ x asked-again: the model asks again for a write it already had an answer to\n"))
        assertPasses(search(Repeat.KeyOfTicket, keyLifetime = Duration.INFINITE))
        val made = search(Repeat.KeyOfTicket, keyLifetime = 24.hours, replay = listOf(FAULT), budget = 0)
        assertPasses(made)
        assertContains(made.text, ONCE_MORE)
        assertContains(made.text, "It knows the key and answers as before: no new effect.")
    }

    @Test
    fun `no key is forgotten between the two asks of one call`() = runTest {
        assertPasses(
            search(Repeat.KeyOfTicket, keyLifetime = 24.hours, second = Second.NeedsPerson) {
                call("close") { it.close("r1"); it.approve("r1") }
            },
        )
    }

    @Test
    fun `a key of the ticket without a lifetime is no counterexample, and the search asks for the lifetime`() = runTest {
        val line = "verifyWrites cannot search: the model asked for \"close_ticket\" once more, as a model may, and the key was the same both times, " +
            "\"close-7\". The search cannot tell whether the outside system still drops the repeated key. Pass for how long it does, such as " +
            "keyLifetime = 24.hours, or keyLifetime = Duration.INFINITE when it keeps a key for ever. If it drops none, refuse the second call in " +
            "the allow check of \"close_ticket\"."
        val aCallLater: WriteScenario<HelpDesk>.() -> Unit = {
            call("close") { it.close("r1") }
            call("approve") { it.approve("r1") }
        }
        val reports = listOf(
            search(Repeat.KeyOfTicket),
            search(Repeat.KeyOfTicket, replay = listOf(FAULT), budget = 0),
            search(Repeat.KeyOfTicket, second = Second.NeedsPerson, scenario = aCallLater),
        )
        for (report in reports) {
            assertTrue(report.failed)
            assertEquals(line, report.text)
        }
        assertPasses(search(Repeat.KeyOfTicket, second = Second.Refused))
    }

    @Test
    fun `without a lifetime a second key and a write sent twice are still counterexamples`() = runTest {
        val twoKeys = search(Repeat.NewWrite)
        assertTrue(twoKeys.failed)
        assertContains(twoKeys.text, "Broken rule: The same business write is not made under two keys. ")
        val sentTwice = search(Repeat.KeyOfTicket, sendAgain = true)
        assertTrue(sentTwice.failed)
        assertContains(sentTwice.text, "Broken rule: One idempotency key takes effect once. This is a rule of Kait. Replay it with replay = listOf(\"lost@act#1\")")
    }

    @Test
    fun `a write that the scenario calls repeatable passes, and the report does not say that no write was made twice`() = runTest {
        val report = search(Repeat.NewWrite) {
            call("close") { it.close("r1") }
            repeatable("close_ticket")
        }
        assertPasses(report)
        assertContains(report.text, "none was seen to be the same write under a second key, but for what the scenario calls repeatable: close_ticket.")
    }

    @Test
    fun `a second ask that the tool refuses or a person must approve is no finding`() = runTest {
        val refused = search(Repeat.NewWrite, second = Second.Refused, replay = listOf(FAULT), budget = 0)
        assertPasses(refused)
        assertContains(refused.text, ONCE_MORE)
        val waits = search(Repeat.NewWrite, second = Second.NeedsPerson, replay = listOf(FAULT), budget = 0)
        assertPasses(waits)
        assertContains(waits.text, "stores a request for a person's approval of step \"tool-call:1:0\"")
    }

    @Test
    fun `the model does not ask again while the outcome of another write of the run is unknown`() = runTest {
        val both = { FakeModel.byRound(FakeStep.toolCalls(close, tell), done) }
        val report = search(Repeat.KeyOfTicket, 24.hours, replay = listOf("lost@act#2 + $FAULT"), budget = 0, model = both)
        assertPasses(report)
        assertContains(report.text, "Never reached: $FAULT of \"lost@act#2 + $FAULT\".")
    }

    @Test
    fun `a second ask that a person approves a call later is still the same write`() = runTest {
        val report = search(Repeat.NewWrite, second = Second.NeedsPerson, replay = listOf(FAULT), budget = 0) {
            call("close") { it.close("r1") }
            call("approve") { it.approve("r1") }
        }
        assertTrue(report.failed)
        assertContains(report.text, "Broken rule: The same business write is not made under two keys.")
    }

    // ---- The script goes on as before ----

    @Test
    fun `each kind of script goes on after the second ask, also on a new process`() = runTest {
        val scripts = mapOf<String, () -> ChatModel>(
            "byRound" to { FakeModel.byRound(close, tell, done) },
            "byPrompt" to { FakeModel.byPrompt("Close ticket" to listOf(close, tell, done)) },
            "ofSteps" to { FakeModel.ofSteps(close, tell, done) },
        )
        for ((name, model) in scripts) {
            val report = search(Repeat.KeyOfTicket, 24.hours, listOf(FAULT), budget = 0, model = model)
            assertPasses(report)
            assertContains(report.text, ONCE_MORE, message = name)
            assertContains(report.text, "The write with key \"tell-7\" takes effect.", message = name)
            assertContains(report.text, "\"close\" returns \"Closed.\"", message = name)
        }
        for (name in listOf("byRound", "byPrompt")) {
            for (stop in listOf("stop-after@StepStart#2", "stop-after@StepEnd#2", "stop-before@StepStart#3", "stop-after@StepEnd#3")) {
                val history = "$FAULT + $stop"
                val report = search(Repeat.KeyOfTicket, 24.hours, listOf(history), budget = 0, model = scripts.getValue(name)) {
                    call("close") { it.close("r1") }
                    recover { desk -> if (store.loadRun("r1") != null) desk.close("r1") }
                }
                assertFalse("Never reached" in report.text, "$name, $history: ${report.text}")
                assertFalse("asked the model for a reply its script does not have" in report.text, "$name, $history: ${report.text}")
            }
        }
        assertPasses(search(Repeat.KeyOfTicket, 24.hours, model = scripts.getValue("byRound")))
        assertPasses(search(Repeat.KeyOfTicket, 24.hours, model = scripts.getValue("byPrompt")))
    }

    @Test
    fun `the first of two writes asked for twice is found, though the script has a step of that number`() = runTest {
        val report = search(Repeat.NewWrite, keyLifetime = 24.hours, model = { FakeModel.byRound(close, tell, done) })
        assertTrue(report.failed)
        assertContains(report.text, "Replay it with replay = listOf(\"$FAULT\")")
        assertContains(report.text, "\"close_ticket\" took effect twice with the same arguments, under the keys \"r1:0:0\", \"r1:1:0\".")
    }

    @Test
    fun `a script by arrival order is not blamed for the second ask`() = runTest {
        val report = search(Repeat.NewWrite, model = { FakeModel.ofSteps(close, done) }, replay = listOf(FAULT), budget = 0)
        assertTrue(report.failed)
        assertContains(report.text, "Broken rule: The same business write is not made under two keys.")
        assertFalse("ofSteps" in report.text, report.text)
    }

    @Test
    fun `every kind of scripted model answers a request with the second exchange as it answers the one without`() = runTest {
        val call = ToolCall("call_1", "close_ticket", buildJsonObject { })
        val asked = listOf(Message.User("Close ticket 7."), Message.Assistant("", listOf(call)), Message.ToolOutput("call_1", "closed"))
        val again = SecondAsk.again(call)
        val twice = asked + Message.Assistant("", listOf(again)) + Message.ToolOutput(again.id, "closed")
        val seen = mutableListOf<ModelRequest>()
        val models = mapOf<String, () -> FakeModel>(
            "byRound" to { FakeModel.byRound(close, tell, done) },
            "byPrompt" to { FakeModel.byPrompt("Close ticket" to listOf(close, tell, done)) },
            "ofSteps" to { FakeModel.ofSteps(tell, done) },
            "handler" to { FakeModel { request -> ModelResponse(Message.Assistant("round ${request.step}")).also { seen += request } } },
        )
        for ((name, model) in models) {
            val one = model()
            val other = model()
            val without = ModelRequest(one, asked).withStep(1)
            val with = ModelRequest(other, twice).withStep(2)
            assertEquals(one.complete(without).message, other.complete(with).message, name)
            assertEquals(twice, other.requests.single().messages, name)
            assertEquals(textOf(model().stream(without)), textOf(model().stream(with)), name)
        }
        assertTrue(seen.all { it.messages == asked && it.step == 1 }, "$seen")
    }

    private suspend fun textOf(chunks: Flow<ModelChunk>): String = chunks.toList().joinToString { "${it.textDelta} ${it.toolCalls}" }

    // ---- What was played ----

    @Test
    fun `the first line of a pass claims no second ask that was not made`() = runTest {
        val orders = "Other orders of calls: searchMoves."
        val why = "(only a FakeModel that is asked for a reply after the write asks again, within the budget)"
        val two: () -> ChatModel = { FakeModel.byRound(close, tell, done) }
        assertPasses(
            search(Repeat.KeyOfTicket, 24.hours, model = two, budget = 1),
            "The model asked as your script says, and for no write a second time $why. $orders",
        )
        val other = { FakeModel.byRound(close, tell, done).let { script -> object : ChatModel by script {} } }
        assertPasses(search(Repeat.KeyOfTicket, 24.hours, model = other), "The model asked as your script says, and once more for each write. $orders")
        val own: () -> ChatModel = {
            object : ChatModel {
                override val providerKind = "own"

                override suspend fun complete(request: ModelRequest): ModelResponse =
                    if (request.messages.none { it is Message.Assistant }) {
                        ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "close_ticket", argumentsObject("""{"id":"7"}""") { it }))))
                    } else {
                        ModelResponse(Message.Assistant("Closed."))
                    }

                override fun stream(request: ModelRequest): Flow<ModelChunk> = error("not streamed")
            }
        }
        assertPasses(search(Repeat.NewWrite, model = own), "The model asked as your script says, and for no write a second time $why. $orders")
        assertPasses(
            search(Repeat.KeyOfTicket, 24.hours, replay = listOf(FAULT), budget = 0),
            "Only the histories of replay were played, and nothing was searched (budget = 0).",
        )
    }
}
