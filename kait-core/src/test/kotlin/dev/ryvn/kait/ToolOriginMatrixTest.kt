@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
internal data class OriginItem(val item: String)

/** How a call ends depends on where it came from: the agent loop, the run scope's tool port, or an approval call. */
class ToolOriginMatrixTest {
    private val handlerRuns = AtomicInteger()
    private val testClock = TestClock(at("09:00"))

    private fun args(item: String): JsonObject = buildJsonObject { put("item", item) }

    private fun allow(input: OriginItem): ToolDecision =
        if (input.item == "blocked") ToolDecision.Deny("blocked item") else ToolDecision.Allow

    private fun agent(
        chatModel: ChatModel,
        throwErrors: Boolean,
        store: ExecutionStore? = null,
        configure: AgentBuilder<Unit>.() -> Unit = {},
    ): Agent<Unit> = createAgent<Unit> {
        model = chatModel
        throwOnToolError = throwErrors
        maxRetries = 0
        clock = testClock
        executionStore = store
        tools {
            readTool<OriginItem>("lookup", "Look up an item", allow = { input, _ -> allow(input) }) { input, _ ->
                handlerRuns.incrementAndGet()
                "found ${input.item}"
            }
            writeTool<OriginItem>("charge", "Charge an item", allow = { input, _ -> allow(input) }, repeat = WriteRepeat.NewWrite) { input, _, _ ->
                handlerRuns.incrementAndGet()
                "charged ${input.item}"
            }
            writeTool<OriginItem>(
                "refund", "Refund an item",
                allow = { input, _ -> allow(input) },
                idempotencyKey = { input, _ -> "refund:${input.item}" },
            ) { input, _, _ ->
                handlerRuns.incrementAndGet()
                "refunded ${input.item}"
            }
            if (store != null) {
                writeTool<OriginItem>(
                    "transfer", "Transfer an item",
                    allow = { input, _ -> allow(input) },
                    idempotencyKey = { input, _ -> "transfer:${input.item}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "v1" },
                        approvers = { _, decidedBy -> decidedBy == "bob" },
                        expiresIn = 30.minutes,
                    ),
                ) { input, _, _ ->
                    handlerRuns.incrementAndGet()
                    "transferred ${input.item}"
                }
            }
        }
        configure()
    }

    @Test
    fun `a loop call the gate denies runs no handler and sends one started and finished pair`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup", args("blocked")), FakeStep.reply("done"))

        val events = agent(model, throwErrors = false).stream("go", Unit).toList()

        val toolEvents = events.filter { it is AgentEvent.ToolStarted || it is AgentEvent.ToolFinished }
        assertEquals(2, toolEvents.size)
        assertIs<AgentEvent.ToolStarted>(toolEvents[0])
        val finished = assertIs<AgentEvent.ToolFinished>(toolEvents[1])
        assertEquals("Error: tool call denied: blocked item", finished.result)
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue(finished.isError)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a loop call the gate denies throws only when the agent throws tool errors`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup", args("blocked")), FakeStep.reply("done"))

        val denied = assertFailsWith<ToolDeniedException> { agent(model, throwErrors = true).invoke("go", Unit) }

        assertEquals("blocked item", denied.reason)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a loop reply truncated by length runs none of its calls and throws only in throw mode`() = runTest {
        fun cutModel() = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "charge", arguments = args("x"), finishReason = FinishReason.Length),
            FakeStep.reply("done"),
        )

        val returned = agent(cutModel(), throwErrors = false).invoke("go", Unit)
        val thrown = assertFailsWith<ToolException> { agent(cutModel(), throwErrors = true).invoke("go", Unit) }

        val output = returned.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError && "truncated (finishReason=LENGTH)" in output.text, output.text)
        assertEquals("charge", thrown.toolName)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a port call returns its refusal even when the agent throws tool errors`() = runTest {
        val results = agent(FakeModel.scripted("unused"), throwErrors = true).runScope(Unit) {
            listOf(
                tools.call(ToolCall("c1", "lookup", args("blocked")), step = 0, index = 0),
                tools.call(ToolCall("c2", "missing", args("x")), step = 0, index = 1),
            )
        }

        assertEquals(listOf(ToolCallOutcome.Rejected, ToolCallOutcome.Rejected), results.map { it.outcome })
        assertEquals("Error: tool call denied: blocked item", results[0].text)
        assertEquals("Error: Unknown tool 'missing'.", results[1].text)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a port call from a reply truncated by length is refused before the gate and returned`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(id = "cut", name = "lookup", arguments = args("x"), finishReason = FinishReason.Length),
        )

        val result = agent(model, throwErrors = true).runScope(Unit) {
            val reply = this.model.complete(ModelPortRequest(listOf(Message.User("go"))).withTools(tools.tools))
            tools.call(reply.message.toolCalls.single(), step = 0, index = 0)
        }

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertTrue("was truncated (finishReason=LENGTH)" in result.text, result.text)
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `KAIT-E218 refuses only an unkeyed write through a stored port outside a durable step`() = runTest {
        val store = InMemoryExecutionStore(clock = testClock)
        val stored = agent(FakeModel.scripted("unused"), throwErrors = false, store)

        val outside = assertFailsWith<KaitConfigurationException> {
            stored.runScope(store, "run-outside", Unit) { tools.call(ToolCall("c1", "charge", args("x")), step = 0, index = 0) }
        }
        assertEquals("KAIT-E218", outside.code)
        assertEquals(0, handlerRuns.get())

        val inStep = stored.runScope(store, "run-in-step", Unit) {
            durableStep<String>("pay", 1, boundTo = "x") { tools.call(ToolCall("c1", "charge", args("x")), step = 0, index = 0).text }
        }
        val keyed = stored.runScope(store, "run-keyed", Unit) { tools.call(ToolCall("c1", "refund", args("x")), step = 0, index = 0) }
        val volatile = agent(FakeModel.scripted("unused"), throwErrors = false).runScope(Unit) {
            tools.call(ToolCall("c1", "charge", args("x")), step = 0, index = 0)
        }

        assertEquals("charged x", inStep)
        assertEquals(ToolCallOutcome.Completed, keyed.outcome)
        assertEquals(ToolCallOutcome.Completed, volatile.outcome)
        assertEquals(3, handlerRuns.get())
    }

    @Test
    fun `an approval call returns the gate's refusal and asks nobody, even when the agent throws tool errors`() = runTest {
        val store = InMemoryExecutionStore(clock = testClock)

        val call = agent(FakeModel.scripted("unused"), throwErrors = true, store).runScope(store, "run-denied", Unit) {
            callAfterApproval("pay", 1, "transfer", args("blocked"), "alice", "acme", "v1", at("10:00"))
        }

        val done = assertIs<ApprovalCall.Done>(call)
        assertEquals(ToolCallOutcome.Rejected, done.result.outcome)
        assertEquals("Error: tool call denied: blocked item", done.result.text)
        assertTrue(store.loadRun("run-denied")!!.approvals.isEmpty())
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a middleware that answers without its handler runs no tool and starts no approval step`() = runTest {
        val store = InMemoryExecutionStore(clock = testClock)
        val agent = agent(FakeModel.ofSteps(FakeStep.toolCall("lookup", args("x")), FakeStep.reply("done")), throwErrors = false, store) {
            middleware { wrapToolCall { request, _ -> ToolResult(request.call.id, "answered by middleware", isError = false) } }
        }
        suspend fun pay(): ApprovalCall = agent.runScope(store, "run-substituted", Unit) {
            callAfterApproval("pay", 1, "transfer", args("x"), "alice", "acme", "v1", at("10:00"))
        }

        val waiting = assertIs<ApprovalCall.Waiting>(pay())
        store.decideApproval("run-substituted", waiting.approval.approvalId, approved = true, decidedBy = "bob")
        val done = assertIs<ApprovalCall.Done>(pay())
        val looped = agent.invoke("go", Unit)

        assertEquals("answered by middleware", done.result.text)
        assertNull(store.loadRun("run-substituted")!!.stepRecord(StepKey("pay", 1)))
        assertEquals("answered by middleware", looped.messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertEquals(0, handlerRuns.get())
    }
}
