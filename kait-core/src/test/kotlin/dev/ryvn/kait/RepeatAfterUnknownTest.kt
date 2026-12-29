@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/**
 * A refund whose answer was lost, and a model that asks for the same refund again, as it does when the user says that it
 * failed: in the same turn, in the next one, and after a person settled the first refund. A durable turn does not send it
 * while the first one is not settled; `invoke` does, and so does a run that cannot tell that it is the same refund.
 */
class RepeatAfterUnknownTest {
    @Serializable
    private data class Refund(val id: String, val reason: String = "")

    /** How the tool names a repeat: by the refund's id, not at all, or by a record of the application's own in its handler. */
    private enum class Tool { Keyed, NewWrite, Recorded, Limited, Approved }

    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val history = InMemoryCheckpointer()

    /** The key of each refund the payment system got; the first one's answer is lost, unless a test says otherwise. */
    private val sent = CopyOnWriteArrayList<String>()

    @Volatile
    private var answer: () -> String = { if (sent.size == 1) throw IOException("The answer was lost.") else "refund ${sent.size}" }

    /** What the application was told of each call that was refused. */
    private val denied = CopyOnWriteArrayList<KaitException>()

    private val refund = FakeStep.toolCall("refund", buildJsonObject { put("id", "o-7") })
    private val firstStep = StepKey("tool-call:0:0", 0)
    private val owner = TurnOwner("ana", "acme")

    private fun send(key: String): String {
        sent += key
        return answer()
    }

    private fun agent(tool: Tool, model: FakeModel, durable: Boolean = true, saved: ExecutionStore = store, strict: Boolean = false): Agent<Unit> = createAgent<Unit> {
        this.model = model
        checkpointer = history
        if (durable) executionStore = saved
        maxRetries = 0
        throwOnToolError = strict
        middleware { onToolRejected { _, error -> denied += error } }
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
                Tool.Approved -> writeTool<Refund>(
                    "refund", "Refunds an order.", allow = allow, idempotencyKey = key,
                    approval = requireApproval(
                        principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                        approvers = { _, by -> by == "manager" }, expiresIn = 30.minutes,
                    ),
                ) { _, _, sentAs -> send(sentAs) }
            }
            writeTool<Refund>("receipt", "Sends a receipt.", allow = allow, idempotencyKey = key) { _, _, sentAs -> "receipt $sentAs" }
        }
    }

    /** What the model read of each call in its last request. */
    private fun read(model: FakeModel): List<String> =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    /** Runs a turn whose model calls the refund [times] times and then answers. */
    private suspend fun turn(tool: Tool, runId: String, times: Int = 1, saved: ExecutionStore = store): Pair<Result<Turn>, FakeModel> {
        val model = FakeModel.ofSteps(*Array(times) { refund }, FakeStep.reply("done"))
        return runCatching { agent(tool, model, saved = saved).start("Refund o-7", Unit, runId, "chat", owner = null) } to model
    }

    /** That the one call of [turn] was refused, its model read so, and the application was told which request is open. */
    private fun assertNotSentAgain(turn: Pair<Result<Turn>, FakeModel>, over: String) {
        assertEquals(listOf(ToolCallOutcome.Rejected), assertIs<Turn.Completed>(turn.first.getOrThrow()).result.toolCalls.map { it.outcome })
        assertEquals(TOLD_NOT_SENT_AGAIN, read(turn.second).last())
        assertContains(assertIs<ToolDeniedException>(denied.single()).reason, "step 'tool-call:0:0' version 0 of run '$over'")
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
            assertEquals(emptyList(), denied, "$tool")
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
    fun `a durable turn does not send the refund again at a later model step and ends over the first one`() = runBlocking {
        for ((tool, runId) in listOf(Tool.Keyed to "keyed", Tool.NewWrite to "new")) {
            val other = RepeatAfterUnknownTest()

            val (turn, model) = other.turn(tool, runId, times = 2)

            val key = if (tool == Tool.Keyed) "refund:o-7" else "new:0:0"
            assertEquals(listOf(key), other.sent, "$tool")
            assertEquals(listOf(TOLD_UNKNOWN, TOLD_NOT_SENT_AGAIN), other.read(model), "$tool")
            assertStopped(turn, runId)
            assertEquals(listOf(runId to key), other.open())
            assertContains(assertIs<ToolDeniedException>(other.denied.single()).reason, "step 'tool-call:0:0' version 0 of run '$runId'")
            val outcomes = other.store.loadRun(runId)!!.toolWrites().map { it.outcome }
            assertEquals(listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Rejected), outcomes, "$tool")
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
    fun `a new run does not send a refund whose own key is open in another run, and completes`() = runBlocking {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")

        val second = turn(Tool.Keyed, "r2")

        assertNotSentAgain(second, over = "r1")
        assertFalse(TOLD_UNKNOWN in read(second.second), "the first turn was not saved, so its model reads nothing of it")
        assertEquals(listOf("refund:o-7"), sent)
        assertEquals(listOf("r1" to "refund:o-7"), open())
    }

    @Test
    fun `a new run sends the refund again when only Kait named the first one`() = runBlocking {
        assertStopped(turn(Tool.NewWrite, "r1").first, "r1")

        val (turn, model) = turn(Tool.NewWrite, "r2")

        assertIs<Turn.Completed>(turn.getOrThrow())
        assertEquals(listOf("r1:0:0", "r2:0:0"), sent)
        assertEquals(listOf("refund 2"), read(model))
        assertEquals(listOf("r1" to "r1:0:0"), open())
    }

    @Test
    fun `a refund that another run is still sending is not sent beside it`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val held = createAgent<Unit> {
            model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
            executionStore = store
            tools {
                writeTool<Refund>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "refund:${it.id}" }) { _, _, _ ->
                    entered.complete(Unit)
                    finish.await()
                    "refund 1"
                }
            }
        }
        val first = async { held.start("Refund o-7", Unit, "r1", owner = null) }
        entered.await()

        assertNotSentAgain(turn(Tool.Keyed, "r2"), over = "r1")

        finish.complete(Unit)
        assertIs<Turn.Completed>(first.await())
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `a store that finds no run by a key lets the next run send the refund, as before`() = runBlocking {
        val unlisted = object : ExecutionStore by store {
            override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
                throw KaitConfigurationException("KAIT-E245", "This store does not list its runs.")
        }
        val (first, same) = turn(Tool.Keyed, "r1", times = 2, saved = unlisted)
        assertStopped(first, "r1")
        assertEquals(TOLD_NOT_SENT_AGAIN, read(same).last(), "the run's own steps are known without looking for a key")

        assertIs<Turn.Completed>(turn(Tool.Keyed, "r2", saved = unlisted).first.getOrThrow())

        assertEquals(listOf("refund:o-7", "refund:o-7"), sent)
    }

    @Test
    fun `a refund that a person approved is sent though an earlier one is open`() = runBlocking {
        for (runId in listOf("r1", "r2")) {
            val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
            val asked = assertIs<Turn.AwaitingApproval>(agent(Tool.Approved, model).start("Refund o-7", Unit, runId, owner = owner))
            val approved = ApprovalDecision.approve(asked.approvals.single().approvalId, by = "manager")
            val ended = runCatching { agent(Tool.Approved, model).resume(runId, Unit, owner, approved) }
            if (runId == "r1") assertStopped(ended, "r1") else assertIs<Turn.Completed>(ended.getOrThrow())
        }

        assertEquals(listOf("refund:o-7", "refund:o-7"), sent)
        assertEquals(emptyList(), denied)
    }

    @Test
    fun `a strict turn is stopped by the refusal, which names the open request`() = runBlocking {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")

        val thrown = assertFailsWith<ToolDeniedException> {
            agent(Tool.Keyed, FakeModel.ofSteps(refund, FakeStep.reply("done")), strict = true).start("Refund o-7", Unit, "r2", owner = null)
        }

        assertContains(thrown.reason, "of run 'r1'")
        assertEquals(listOf<KaitException>(thrown), denied)
        assertEquals(listOf("refund:o-7"), sent)
    }

    @Test
    fun `an open refund does not hold up another tool that has the same key`() = runBlocking {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")
        val model = FakeModel.ofSteps(FakeStep.toolCall("receipt", buildJsonObject { put("id", "o-7") }), FakeStep.reply("done"))

        assertIs<Turn.Completed>(agent(Tool.Keyed, model).start("Send the receipt", Unit, "r2", owner = null))

        assertEquals(listOf("receipt refund:o-7"), read(model))
    }

    @Test
    fun `within one run an open refund does not hold up another tool that has the same key`() = runBlocking {
        val model = FakeModel.ofSteps(refund, FakeStep.toolCall("receipt", buildJsonObject { put("id", "o-7") }), FakeStep.reply("done"))

        assertStopped(runCatching { agent(Tool.Keyed, model).start("Refund o-7", Unit, "r1", owner = null) }, "r1")

        assertEquals(listOf(TOLD_UNKNOWN, "receipt refund:o-7"), read(model))
        assertEquals(emptyList(), denied)
    }

    @Test
    fun `a new run does not send a refund that is open in a run that waits for a person`() = runBlocking {
        val waiting = createAgent<Unit> {
            model = FakeModel.ofSteps(refund, FakeStep.toolCall("voucher", buildJsonObject { put("id", "o-7") }))
            executionStore = store
            maxRetries = 0
            tools {
                val allow = { _: Refund, _: Unit -> ToolDecision.Allow }
                writeTool<Refund>("refund", "Refunds an order.", allow = allow, idempotencyKey = { it, _ -> "refund:${it.id}" }) { _, _, sentAs -> send(sentAs) }
                writeTool<Refund>(
                    "voucher", "Sends a voucher.", allow = allow, idempotencyKey = { it, _ -> "voucher:${it.id}" },
                    approval = requireApproval(
                        principal = { _, _ -> "ana" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "v1" },
                        approvers = { _, by -> by == "manager" }, expiresIn = 30.minutes,
                    ),
                ) { _, _, sentAs -> "voucher $sentAs" }
            }
        }
        assertIs<Turn.AwaitingApproval>(waiting.start("Refund o-7", Unit, "r1", owner = owner))
        assertEquals(RunStatus.Waiting, store.loadRun("r1")!!.run.status)

        assertNotSentAgain(turn(Tool.Keyed, "r2"), over = "r1")

        assertEquals(listOf("refund:o-7"), sent)
    }

    @Test
    fun `a key with a NUL character is not looked for in other runs, so the next run sends the refund again`() = runBlocking {
        val id = "o" + Char(0)
        suspend fun refunded(runId: String) = runCatching {
            val model = FakeModel.ofSteps(FakeStep.toolCall("refund", buildJsonObject { put("id", id) }), FakeStep.reply("done"))
            agent(Tool.Keyed, model).start("Refund it", Unit, runId, owner = null)
        }
        assertStopped(refunded("r1"), "r1")

        assertIs<Turn.Completed>(refunded("r2").getOrThrow())

        assertEquals(listOf("refund:$id", "refund:$id"), sent)
    }

    @Test
    fun `a store that fails over its setup while it looks for a key stops the turn, and nothing is sent`() = runBlocking {
        val misconfigured = object : ExecutionStore by store {
            override suspend fun listRuns(limit: Int, afterRunId: String?, status: RunStatus?, idempotencyKey: String?): List<RunSnapshot> =
                throw KaitConfigurationException("KAIT-E999", "The table of the runs is missing.")
        }

        val (stopped, _) = turn(Tool.Keyed, "r1", saved = misconfigured)

        assertEquals("KAIT-E999", assertIs<KaitConfigurationException>(stopped.exceptionOrNull(), "$stopped").code)
        assertEquals(emptyList(), sent)
    }

    @Test
    fun `a refund that is not sent again is logged with its run, step and tool and with the open request`() = runBlocking {
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")
        CapturedLogs.clear()

        val model = FakeModel.ofSteps(FakeStep.toolCall("receipt", buildJsonObject { put("id", "o-7") }), refund, FakeStep.reply("done"))
        assertIs<Turn.Completed>(agent(Tool.Keyed, model).start("Refund o-7", Unit, "r2", owner = null))

        val line = CapturedLogs.from("dev.ryvn.kait").single { it.level == Level.WARN }
        assertContains(line.message, "A write was not sent: an earlier request for it has no recorded end.")
        assertEquals(
            mapOf<String, Any?>("runId" to "r2", "step" to "tool-call:1:0", "tool" to "refund", "earlierRunId" to "r1", "earlierStep" to "tool-call:0:0"),
            line.keyValues,
        )
    }

    @Test
    fun `a refund whose handler starts the turn that sends it is not held up by its own step`() = runBlocking {
        answer = { "refund ${sent.size}" }
        val billing = agent(Tool.Keyed, FakeModel.ofSteps(refund, FakeStep.reply("sent")))
        val desk = createAgent<Unit> {
            model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
            executionStore = store
            tools {
                writeTool<Refund>("refund", "Refunds an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "refund:${it.id}" }) { it, _, _ ->
                    assertIs<Turn.Completed>(billing.start("Refund ${it.id}", Unit, "inner", owner = null)).result.text
                }
            }
        }

        val done = assertIs<Turn.Completed>(desk.start("Refund o-7", Unit, "outer", owner = null))

        assertEquals(listOf(ToolCallOutcome.Completed), done.result.toolCalls.map { it.outcome })
        assertEquals(listOf("refund:o-7"), sent)
    }

    @Test
    fun `an open refund is found behind many runs that have its key, and not in a run that was finished over it`() = runBlocking {
        val intent = buildJsonObject { put("v", 1); put("tool", "receipt"); put("idempotencyKey", "refund:o-7") }
        repeat(120) { index ->
            val runId = "a%03d".format(index)
            store.startStep(runId, firstStep, intent, store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION))
        }
        assertStopped(turn(Tool.Keyed, "r1").first, "r1")
        assertNotSentAgain(turn(Tool.Keyed, "r2"), over = "r1")

        store.finishRun("r1", evenWithStartedSteps = true)

        assertIs<Turn.Completed>(turn(Tool.Keyed, "r3").first.getOrThrow())
        assertEquals(2, sent.size)
    }

    private fun inOtherWords(id: String = "o-7") =
        FakeStep.toolCall("refund", buildJsonObject { put("id", id); put("reason", "The user sees no refund.") })

    /** Runs a turn whose model calls the refund and then, at the next model step, the refund of [id] in other words. */
    private suspend fun reworded(tool: Tool, runId: String, id: String = "o-7"): Pair<Result<Turn>, FakeModel> {
        val model = FakeModel.ofSteps(refund, inOtherWords(id), FakeStep.reply("done"))
        return runCatching { agent(tool, model).start("Refund o-7", Unit, runId, owner = null) } to model
    }

    @Test
    fun `within one run a refund under the same key of its own is not sent again in other words`() = runBlocking {
        val (turn, model) = reworded(Tool.Keyed, "r1")

        assertStopped(turn, "r1")
        assertEquals(listOf("refund:o-7"), sent)
        assertEquals(listOf(TOLD_UNKNOWN, TOLD_NOT_SENT_AGAIN), read(model))
        assertContains(assertIs<ToolDeniedException>(denied.single()).reason, "step 'tool-call:0:0' version 0 of run 'r1'")
        assertEquals(listOf("r1" to "refund:o-7"), open())
    }

    @Test
    fun `within one run a refund under another key of its own is sent beside an open one`() = runBlocking {
        val (turn, model) = reworded(Tool.Keyed, "r1", id = "o-8")

        assertStopped(turn, "r1")
        assertEquals(listOf("refund:o-7", "refund:o-8"), sent)
        assertEquals(listOf(TOLD_UNKNOWN, "refund 2"), read(model))
        assertEquals(emptyList(), denied)
    }

    @Test
    fun `within one run a refund that only Kait names is known by its arguments, so other words are sent`() = runBlocking {
        val (turn, model) = reworded(Tool.NewWrite, "r1")

        assertStopped(turn, "r1")
        assertEquals(listOf("r1:0:0", "r1:1:0"), sent)
        assertEquals(listOf(TOLD_UNKNOWN, "refund 2"), read(model))
        assertEquals(emptyList(), denied)
    }

    @Test
    fun `once a person settled the refund as failed its turn sends it in other words`() = runBlocking {
        settled(Tool.Keyed, landed = false)
        val model = FakeModel.ofSteps(inOtherWords(), FakeStep.reply("done"))

        assertIs<Turn.Completed>(agent(Tool.Keyed, model).resume("r1", Unit, owner = null))

        assertEquals(listOf("no such refund", "refund 2"), read(model))
        assertEquals(listOf("refund:o-7", "refund:o-7"), sent)
    }

    @Test
    fun `two equal refunds of one reply are both sent`() = runBlocking {
        val twice = FakeModel { request ->
            val asks = if (request.messages.any { it is Message.ToolOutput }) emptyList() else List(2) { ToolCall("c$it", "refund", buildJsonObject { put("id", "o-8") }) }
            ModelResponse(Message.Assistant(if (asks.isEmpty()) "done" else "", asks))
        }
        assertStopped(runCatching { agent(Tool.Keyed, twice).start("Refund o-8", Unit, "twice", owner = null) }, "twice")
        assertEquals(listOf("refund:o-8", "refund:o-8"), sent)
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
        val (_, next) = turn(Tool.Recorded, "r2")
        val model = FakeModel.ofSteps(refund, FakeStep.reply("done"))
        val invoked = agent(Tool.Recorded, model, durable = false).invoke("Do it again", Unit)

        assertEquals(listOf("refund-o-7:refund@1"), sent)
        assertEquals(listOf(TOLD_UNKNOWN, TOLD_NOT_SENT_AGAIN), read(same))
        assertEquals(listOf(TOLD_NOT_SENT_AGAIN), read(next))
        assertEquals(listOf(TOLD_UNKNOWN), read(model))
        assertEquals(listOf(ToolCallOutcome.Unknown), invoked.toolCalls.map { it.outcome })
        assertEquals(setOf("refund-o-7" to "refund-o-7:refund@1", "r1" to "refund:o-7"), open().toSet())
    }

    @Test
    fun `a recorded refund of a durable turn has two open steps, and the next run goes on once both are settled`() = runBlocking {
        for (landed in listOf(true, false)) {
            val other = RepeatAfterUnknownTest()
            assertStopped(other.turn(Tool.Recorded, "r1").first, "r1")
            other.clock.passWriteLeases()
            suspend fun settle(runId: String, step: StepKey) =
                if (landed) other.store.reconcileCompleted(runId, step, "refunded, receipt 9") else other.store.reconcileFailed(runId, step, "no such refund")
            settle("refund-o-7", StepKey("refund", 1))
            assertEquals(listOf(TOLD_NOT_SENT_AGAIN), other.read(other.turn(Tool.Recorded, "r2").second), "$landed")

            settle("r1", firstStep)
            val (turn, model) = other.turn(Tool.Recorded, "r3")

            assertIs<Turn.Completed>(turn.getOrThrow())
            val keys = listOf("refund-o-7:refund@1", "refund-o-7:refund@2")
            assertEquals(if (landed) keys.take(1) else keys, other.sent, "$landed")
            assertEquals(if (landed) "refunded, receipt 9" else "refund 2", other.read(model).last(), "$landed")
        }
    }

    @Test
    fun `a limit of one for each refund lets no second one through until the first is settled as failed`() = runBlocking {
        val (first, same) = turn(Tool.Limited, "r1", times = 2)
        assertStopped(first, "r1")
        assertEquals(TOLD_NOT_SENT_AGAIN, read(same).last(), "what is said of an open refund comes before what the limit says")
        assertEquals(TOLD_NOT_SENT_AGAIN, read(turn(Tool.Limited, "r2").second).last())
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
