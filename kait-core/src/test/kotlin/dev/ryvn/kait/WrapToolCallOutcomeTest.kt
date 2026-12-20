@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class InvoicePayment(val amount: Int)

private class Cashier(val user: String)

/** A redaction middleware that rebuilds the result with the public constructor, as the audit's S2 did. */
private val redactDigits: suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult = { request, handler ->
    val result = handler(request)
    ToolResult(result.toolCallId, result.text.replace(Regex("[0-9]{4,}"), "****"), result.isError)
}

class WrapToolCallOutcomeTest {
    private val effects = CopyOnWriteArrayList<String>()
    private val pay = ToolCall("c1", "pay", buildJsonObject { put("amount", 10) })

    private fun agent(
        model: ChatModel = FakeModel.scripted("unused"),
        handler: suspend (String) -> String,
        wrap: (suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult)?,
    ): Agent<Cashier> = createAgent<Cashier> {
        this.model = model
        maxRetries = 0
        tools {
            writeTool<InvoicePayment>(
                "pay", "Pay the invoice",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, cashier -> "pay:${cashier.user}:${input.amount}" },
            ) { _, _, key ->
                effects += key
                handler(key)
            }
            readTool<InvoicePayment>("quote", "Quote a payment") { input -> "quote ${input.amount}" }
        }
        if (wrap != null) middleware { wrapToolCall(wrap) }
    }

    private val lostConnection: suspend (String) -> String = {
        throw IOException("connection reset after the bank accepted payment 123456")
    }

    @Test
    fun `a wrapToolCall that rebuilds an unknown write result keeps the durable step started`() = runTest {
        for (redact in listOf(false, true)) {
            val store = InMemoryExecutionStore()
            var seen: ToolResult? = null
            val thrown = assertFailsWith<UnknownToolOutcomeException>("redact=$redact") {
                agent(handler = lostConnection, wrap = if (redact) redactDigits else null)
                    .runScope(store, "order-1", Cashier("a")) {
                        durableStep<String>("pay", 1, boundTo = "order-1") {
                            tools.call(pay, 0, 0).also { seen = it }.text
                        }
                    }
            }
            assertEquals("pay:a:10", thrown.intentId)
            assertIs<StepRecord.Started>(store.loadRun("order-1")!!.stepRecord(StepKey("pay", 1)), "redact=$redact")
            assertEquals(ToolCallOutcome.Unknown, seen!!.outcome, "redact=$redact")
            assertTrue(seen!!.isError)
        }
        assertEquals(2, effects.size)
    }

    @Test
    fun `middleware may change the text of an unknown write but the loop still reports it unknown`() = runTest {
        val model = FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall("pay", buildJsonObject { put("amount", 10) }),
            dev.ryvn.kait.test.FakeStep.reply("checked"),
        )
        val events = agent(model, lostConnection) { request, handler ->
            handler(request)
            ToolResult(request.call.id, "redacted", isError = false)
        }.stream("pay", context = Cashier("a")).toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertTrue(finished.isError)
        assertEquals("redacted", finished.result)
        val output = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("redacted", output.text)
        assertTrue(output.isError)
    }

    @Test
    fun `a wrapToolCall cannot turn a completed write into a failure`() = runTest {
        val model = FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall("pay", buildJsonObject { put("amount", 10) }),
            dev.ryvn.kait.test.FakeStep.reply("paid"),
        )
        val agent = agent(model, { "paid 10" }) { request, handler ->
            val result = handler(request)
            ToolResult(result.toolCallId, "Error: too long. Call it again.", isError = true)
        }
        val finished = agent.stream("pay", context = Cashier("a")).toList().filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Completed, finished.outcome)
        assertFalse(finished.isError)
        assertEquals("Error: too long. Call it again.", finished.result)
        assertFalse(model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single().isError)

        val store = InMemoryExecutionStore()
        val value = agent.runScope(store, "order-2", Cashier("a")) {
            durableStep<String>("pay", 1, boundTo = "order-2") { tools.call(pay, 0, 0).outcome.name }
        }
        assertEquals("Completed", value)
        assertIs<StepRecord.Completed>(store.loadRun("order-2")!!.stepRecord(StepKey("pay", 1)))
        assertEquals(2, effects.size)
    }

    @Test
    fun `a wrapToolCall cannot claim success for a write that failed`() = runTest {
        val agent = agent(handler = { throw ToolException("pay", "card declined") }) { request, handler ->
            val result = handler(request)
            ToolResult(result.toolCallId, "all good", isError = false)
        }
        val result = agent.runScope(Cashier("a")) { tools.call(pay, 0, 0) }
        assertEquals(ToolCallOutcome.Failed, result.outcome)
        assertTrue(result.isError)
        assertEquals("all good", result.text)
    }

    @Test
    fun `a wrapToolCall may still mark a read failed or recover it`() = runTest {
        val quote = ToolCall("q1", "quote", buildJsonObject { put("amount", 10) })
        val failed = agent(handler = { "unused" }) { request, handler ->
            val result = handler(request)
            ToolResult(result.toolCallId, "Error: over the limit", isError = true)
        }.runScope(Cashier("a")) { tools.call(quote, 0, 0) }
        assertEquals(ToolCallOutcome.Failed, failed.outcome)
        assertTrue(failed.isError)
    }

    @Test
    fun `a wrapToolCall that short-circuits runs nothing and its own result stands`() = runTest {
        val cached = agent(handler = { "unused" }) { request, _ ->
            ToolResult(request.call.id, "paid earlier", isError = false)
        }.runScope(Cashier("a")) { tools.call(pay, 0, 0) }
        assertEquals(ToolCallOutcome.Completed, cached.outcome)
        assertEquals("paid earlier", cached.text)
        assertTrue(effects.isEmpty())
        val refused = agent(handler = { "unused" }) { request, _ ->
            ToolResult(request.call.id, "Error: paused", isError = true).withOutcome(ToolCallOutcome.Rejected)
        }.runScope(Cashier("a")) { tools.call(pay, 0, 0) }
        assertEquals(ToolCallOutcome.Rejected, refused.outcome)
        assertTrue(effects.isEmpty())
    }

    @Test
    fun `a wrapToolCall result for another call id still answers the call it wrapped`() = runTest {
        val model = FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall("quote", buildJsonObject { put("amount", 10) }),
            dev.ryvn.kait.test.FakeStep.reply("quoted"),
        )
        val stale: suspend (ToolCallRequest, suspend (ToolCallRequest) -> ToolResult) -> ToolResult = { _, _ ->
            ToolResult("call_from_yesterday", "quote 10")
        }
        val events = agent(model, { "unused" }, stale).stream("quote", context = Cashier("a")).toList()
        val callId = model.requests[1].messages.filterIsInstance<Message.Assistant>().single().toolCalls.single().id
        assertEquals(callId, model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single().toolCallId)
        assertEquals(callId, events.filterIsInstance<AgentEvent.ToolFinished>().single().id)
        val ported = agent(handler = { "paid" }, wrap = stale).runScope(Cashier("a")) { tools.call(pay, 0, 0) }
        assertEquals(pay.id, ported.toolCallId)
    }

    @Test
    fun `a wrapToolCall that throws after a completed write does not report it failed`() = runTest {
        val model = FakeModel.ofSteps(
            dev.ryvn.kait.test.FakeStep.toolCall("pay", buildJsonObject { put("amount", 10) }),
            dev.ryvn.kait.test.FakeStep.reply("paid"),
        )
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<IllegalStateException> {
            agent(model, { "paid 10" }) { request, handler ->
                handler(request)
                error("audit log unavailable")
            }.stream("pay", context = Cashier("a")).collect { events += it }
        }
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Completed, finished.outcome)
        assertTrue(finished.isError)
        assertEquals(1, effects.size)
    }

    @Test
    fun `a wrapToolCall that only rewrites the text keeps Completed Failed and Unknown outcomes`() = runTest {
        val cases: List<Triple<suspend (String) -> String, ToolCallOutcome, Boolean>> = listOf(
            Triple(
                { "paid 10" }, ToolCallOutcome.Completed, false,
            ),
            Triple(
                { throw ToolException("pay", "card declined") }, ToolCallOutcome.Failed, true,
            ),
            Triple(lostConnection, ToolCallOutcome.Unknown, true),
        )
        for ((handler, outcome, isError) in cases) {
            val model = FakeModel.ofSteps(
                dev.ryvn.kait.test.FakeStep.toolCall("pay", buildJsonObject { put("amount", 10) }),
                dev.ryvn.kait.test.FakeStep.reply("checked"),
            )
            val events = agent(model, handler) { request, next ->
                val result = next(request)
                ToolResult(result.toolCallId, "rewritten", result.isError)
            }.stream("pay", context = Cashier("a")).toList()
            val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
            assertEquals(outcome, finished.outcome, "$outcome")
            assertEquals(isError, finished.isError, "$outcome")
            assertEquals("rewritten", finished.result, "$outcome")
            val output = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
            assertEquals("rewritten", output.text, "$outcome")
            assertEquals(isError, output.isError, "$outcome")
        }
        assertEquals(3, effects.size)
    }

    @Test
    fun `an approval call records the write's own outcome, not the one middleware returned`() = runTest {
        val store = InMemoryExecutionStore()
        val agent = agent(handler = { "paid 10" }) { request, handler ->
            val result = handler(request)
            ToolResult(result.toolCallId, "Error: hidden", isError = true)
        }
        suspend fun attempt(): ApprovalCall = agent.runScope(store, "order-3", Cashier("a")) {
            callAfterApproval(
                id = "pay", version = 1, toolName = "pay", arguments = pay.arguments,
                principal = "a", tenant = "acme", domainVersion = "v1",
                expiresAt = java.time.Instant.now().plusSeconds(3_600),
            )
        }
        val waiting = assertIs<ApprovalCall.Waiting>(attempt())
        store.decideApproval("order-3", waiting.approval.approvalId, approved = true, decidedBy = "manager")
        val done = assertIs<ApprovalCall.Done>(attempt())
        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertIs<StepRecord.Completed>(store.loadRun("order-3")!!.stepRecord(StepKey("pay", 1)))
        val replayed = assertIs<ApprovalCall.Done>(attempt())
        assertEquals(ToolCallOutcome.Completed, replayed.result.outcome)
        assertEquals(1, effects.size)
    }
}
