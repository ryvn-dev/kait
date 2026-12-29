@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * A refund whose answer was lost, and a model that asks for the same refund again, as it does when the user says that it
 * failed: in the same turn, in the next one, and after a person settled the first refund.
 */
class RepeatAfterUnknownTest {
    @Serializable
    private data class Refund(val id: String)

    /** How the tool names a repeat: by the refund's id, not at all, or by a record of the application's own in its handler. */
    private enum class Tool { Keyed, NewWrite, Recorded, Limited }

    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val history = InMemoryCheckpointer()

    /** The key of each refund the payment system got; the first one's answer is lost, unless a test says otherwise. */
    private val sent = CopyOnWriteArrayList<String>()

    @Volatile
    private var answer: () -> String = { if (sent.size == 1) throw IOException("The answer was lost.") else "refund ${sent.size}" }

    private val refund = FakeStep.toolCall("refund", buildJsonObject { put("id", "o-7") })
    private val firstStep = StepKey("tool-call:0:0", 0)

    private fun send(key: String): String {
        sent += key
        return answer()
    }

    private fun agent(tool: Tool, model: FakeModel, durable: Boolean = true): Agent<Unit> = createAgent<Unit> {
        this.model = model
        checkpointer = history
        if (durable) executionStore = store
        maxRetries = 0
        tools {
            val allow = { _: Refund, _: Unit -> ToolDecision.Allow }
            val key = { it: Refund, _: Unit -> "refund:${it.id}" }
            when (tool) {
                Tool.Keyed -> writeTool<Refund>("refund", "Refunds an order.", allow = allow, idempotencyKey = key) { _, _, sentAs -> send(sentAs) }
                Tool.NewWrite -> writeTool<Refund>("refund", "Refunds an order.", allow = allow, repeat = WriteRepeat.NewWrite) { _, _, sentAs -> send(sentAs) }
                Tool.Recorded -> writeTool<Refund>("refund", "Refunds an order.", allow = allow, idempotencyKey = key) { it, _, _ ->
                    when (val outcome = store.recordedWrite("refund-${it.id}", "refund", boundTo = it.id) { sentAs -> send(sentAs) }) {
                        is WriteOutcome.Done -> outcome.value
                        is WriteOutcome.NotDone -> throw ToolException("refund", outcome.forTheModel)
                        is WriteOutcome.Unknown -> outcome.forTheModel
                    }
                }
                Tool.Limited -> writeTool<Refund>(
                    "refund", "Refunds an order.", allow = allow, idempotencyKey = key,
                    limits = listOf(limitTotal(max = 1, key = { it, _ -> "refund/${it.id}" }, amount = { _, _ -> 1 })),
                ) { _, _, sentAs -> send(sentAs) }
            }
        }
    }

    /** What the model read of each call in its last request. */
    private fun read(model: FakeModel): List<String> =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    /** Runs a turn whose model calls the refund [times] times and then answers. */
    private suspend fun turn(tool: Tool, runId: String, times: Int = 1): Pair<Result<Turn>, FakeModel> {
        val model = FakeModel.ofSteps(*Array(times) { refund }, FakeStep.reply("done"))
        return runCatching { agent(tool, model).start("Refund o-7", Unit, runId, "chat", owner = null) } to model
    }

    private fun assertStopped(turn: Result<Turn>, runId: String, reason: ExecutionConflictReason = ExecutionConflictReason.StepOutcomeUnknown) {
        val stopped = assertIs<ExecutionConflictException>(turn.exceptionOrNull(), "$turn")
        assertEquals(listOf(reason, runId, firstStep), listOf(stopped.reason, stopped.runId, stopped.step))
    }

    private suspend fun open(): List<Pair<String, String>> = store.openWrites().map { it.runId to it.unknown.key }

    /** Leaves the refund of run r1 unknown, and settles it as [landed] or not. */
    private suspend fun settled(tool: Tool, landed: Boolean) {
        assertStopped(turn(tool, "r1").first, "r1")
        clock.passWriteLeases()
        if (landed) store.reconcileCompleted("r1", firstStep, "refunded, receipt 9") else store.reconcileFailed("r1", firstStep, "no such refund")
    }

    @Test
    fun `invoke sends the refund again in the same turn, and the application is told only by the outcomes of its calls`() = runBlocking {
        val keys = mapOf(Tool.Keyed to { _: String -> listOf("refund:o-7", "refund:o-7") }, Tool.NewWrite to { run: String -> listOf("$run:0:0", "$run:1:0") })
        for ((tool, expected) in keys) {
            sent.clear()
            val model = FakeModel.ofSteps(refund, refund, FakeStep.reply("done"))

            val result = agent(tool, model, durable = false).invoke("Refund o-7", Unit)

            assertEquals(expected(result.runId), sent, "$tool")
            assertEquals(listOf(TOLD_UNKNOWN, "refund 2"), read(model), "$tool")
            assertEquals(listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Completed), result.toolCalls.map { it.outcome }, "$tool")
        }
        assertEquals(emptyList(), open())
    }

    @Test
    fun `invoke sends the refund again in the next turn, though its model reads that the first one is unknown`() = runBlocking {
        for (tool in listOf(Tool.Keyed, Tool.NewWrite)) {
            sent.clear()
            val first = agent(tool, FakeModel.ofSteps(refund, FakeStep.reply("done")), durable = false).invoke("Refund o-7", Unit, "chat-$tool")
            val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))

            val second = agent(tool, model, durable = false).invoke("I see no refund, so do it again", Unit, "chat-$tool")

            val expected = if (tool == Tool.Keyed) listOf("refund:o-7", "refund:o-7") else listOf("${first.runId}:0:0", "${second.runId}:0:0")
            assertEquals(expected, sent, "$tool")
            assertEquals(listOf(TOLD_UNKNOWN, "refund 2"), read(model), "$tool")
            assertEquals(listOf(ToolCallOutcome.Completed), second.toolCalls.map { it.outcome }, "$tool")
        }
        assertEquals(emptyList(), open())
    }

    @Test
    fun `a durable turn sends the refund again at a later model step and still ends over the first one`() = runBlocking {
        for ((tool, runId) in listOf(Tool.Keyed to "keyed", Tool.NewWrite to "new")) {
            sent.clear()

            val (turn, model) = turn(tool, runId, times = 2)

            val keys = if (tool == Tool.Keyed) listOf("refund:o-7", "refund:o-7") else listOf("new:0:0", "new:1:0")
            assertEquals(keys, sent, "$tool")
            assertEquals(listOf(TOLD_UNKNOWN, "refund 2"), read(model), "$tool")
            assertStopped(turn, runId)
            assertContains(open(), runId to keys.first())
        }
    }

    @Test
    fun `the same run id asks no model and sends nothing, started again or resumed`() = runBlocking {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")
        val (started, asked) = turn(Tool.Keyed, "r1")
        assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(started.exceptionOrNull(), "$started").reason)

        val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
        suspend fun resumed() = runCatching { agent(Tool.Keyed, model).resume("r1", Unit, owner = null) }
        assertStopped(resumed(), "r1", ExecutionConflictReason.StepRunning)
        clock.passWriteLeases()
        assertStopped(resumed(), "r1")

        assertEquals(emptyList(), asked.requests + model.requests)
        assertEquals(listOf("refund:o-7"), sent)
    }

    @Test
    fun `a new run of the conversation sends the refund again, and its model reads nothing of the first one`() = runBlocking {
        for ((tool, first, second) in listOf(Triple(Tool.Keyed, "k1", "k2"), Triple(Tool.NewWrite, "n1", "n2"))) {
            sent.clear()
            assertStopped(turn(tool, first).first, first)

            val (turn, model) = turn(tool, second)

            assertIs<Turn.Completed>(turn.getOrThrow())
            val keys = if (tool == Tool.Keyed) listOf("refund:o-7", "refund:o-7") else listOf("n1:0:0", "n2:0:0")
            assertEquals(keys, sent, "$tool")
            assertEquals(listOf("refund 2"), read(model).takeLast(1), "$tool")
            assertFalse(TOLD_UNKNOWN in read(model), "$tool")
            assertContains(open(), first to keys.first())
        }
    }

    @Test
    fun `once the next run has saved the conversation the first one cannot be resumed`() = runBlocking<Unit> {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")
        assertIs<Turn.Completed>(turn(Tool.Keyed, "r2").first.getOrThrow())
        store.reconcileCompleted("r1", firstStep, "refunded, receipt 9")

        assertFailsWith<ConversationVersionConflictException> {
            agent(Tool.Keyed, FakeModel.ofSteps(FakeStep.reply("done"))).resume("r1", Unit, owner = null)
        }
    }

    @Test
    fun `after a person settled the refund as failed the next run sends it, a keyed one under the same key`() = runBlocking {
        settled(Tool.Keyed, landed = false)

        val (turn, model) = turn(Tool.Keyed, "r2")

        assertIs<Turn.Completed>(turn.getOrThrow())
        assertEquals(listOf("refund:o-7", "refund:o-7"), sent)
        assertEquals(listOf("refund 2"), read(model))
    }

    @Test
    fun `after a person settled the refund as done the next run sends it again all the same`() = runBlocking {
        for (tool in listOf(Tool.Keyed, Tool.NewWrite)) {
            val other = RepeatAfterUnknownTest()
            other.settled(tool, landed = true)

            val (turn, model) = other.turn(tool, "r2")

            assertIs<Turn.Completed>(turn.getOrThrow())
            assertEquals(if (tool == Tool.Keyed) listOf("refund:o-7", "refund:o-7") else listOf("r1:0:0", "r2:0:0"), other.sent, "$tool")
            assertEquals(listOf("refund 2"), other.read(model), "$tool")
        }
    }

    @Test
    fun `the resumed turn reads what was settled, and its model can have the refund sent again`() = runBlocking {
        for (landed in listOf(true, false)) {
            val other = RepeatAfterUnknownTest()
            other.settled(Tool.Keyed, landed)
            val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))

            assertIs<Turn.Completed>(other.agent(Tool.Keyed, model).resume("r1", Unit, owner = null))

            assertEquals(listOf(if (landed) "refunded, receipt 9" else "no such refund", "refund 2"), other.read(model), "$landed")
            assertEquals(listOf("refund:o-7", "refund:o-7"), other.sent, "$landed")
        }
    }

    @Test
    fun `a refund the handler records under its own id is sent once, in one turn, in the next one and with invoke`() = runBlocking {
        val (first, same) = turn(Tool.Recorded, "r1", times = 2)
        assertStopped(first, "r1")
        val (second, next) = turn(Tool.Recorded, "r2")
        assertStopped(second, "r2")
        val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
        val invoked = agent(Tool.Recorded, model, durable = false).invoke("Do it again", Unit)

        assertEquals(listOf("refund-o-7:refund@1"), sent)
        assertEquals(listOf(TOLD_UNKNOWN, TOLD_UNKNOWN), read(same))
        assertEquals(listOf(TOLD_UNKNOWN), read(next))
        assertEquals(listOf(TOLD_UNKNOWN), read(model))
        assertEquals(listOf(ToolCallOutcome.Unknown), invoked.toolCalls.map { it.outcome })
        assertContains(open(), "refund-o-7" to "refund-o-7:refund@1")
    }

    @Test
    fun `a recorded refund is sent again under a new key once it was settled as failed, and read back once settled as done`() = runBlocking {
        for (landed in listOf(true, false)) {
            val other = RepeatAfterUnknownTest()
            assertStopped(other.turn(Tool.Recorded, "r1").first, "r1")
            other.clock.passWriteLeases()
            val step = StepKey("refund", 1)
            if (landed) other.store.reconcileCompleted("refund-o-7", step, "refunded, receipt 9") else other.store.reconcileFailed("refund-o-7", step, "no such refund")

            val (turn, model) = other.turn(Tool.Recorded, "r2")

            assertIs<Turn.Completed>(turn.getOrThrow())
            val keys = listOf("refund-o-7:refund@1", "refund-o-7:refund@2")
            assertEquals(if (landed) keys.take(1) else keys, other.sent, "$landed")
            assertEquals(listOf(if (landed) "refunded, receipt 9" else "refund 2"), other.read(model), "$landed")
        }
    }

    @Test
    fun `a limit of one for each refund lets no second one through until the first is settled as failed`() = runBlocking {
        val (first, same) = turn(Tool.Limited, "r1", times = 2)
        assertStopped(first, "r1")
        val (second, next) = turn(Tool.Limited, "r2")
        assertEquals(listOf(ToolCallOutcome.Rejected), assertIs<Turn.Completed>(second.getOrThrow()).result.toolCalls.map { it.outcome })
        for (told in listOf(read(same).last(), read(next).last())) assertContains(told, "Tell the user that it was not done.")
        assertEquals(listOf("refund:o-7"), sent)

        clock.passWriteLeases()
        store.reconcileFailed("r1", firstStep, "no such refund")
        assertEquals("refund 2", read(turn(Tool.Limited, "r3").second).last())
        assertEquals(listOf("refund:o-7", "refund:o-7"), sent)
    }

    @Test
    fun `a limit of one for each refund lets no second one through once the first is settled as done`() = runBlocking {
        settled(Tool.Limited, landed = true)

        val (turn, model) = turn(Tool.Limited, "r2")

        assertEquals(listOf(ToolCallOutcome.Rejected), assertIs<Turn.Completed>(turn.getOrThrow()).result.toolCalls.map { it.outcome })
        assertContains(read(model).single(), "Tell the user that it was not done.")
        assertEquals(listOf("refund:o-7"), sent)
    }
}
