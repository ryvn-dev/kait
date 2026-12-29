@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class ToldPinPayment(val order: String)

@Serializable
private data class ToldPinQuote(val amount: Int)

class ToldSentencesPinTest {
    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("order") { put("type", "string") }
        }
    }
    private val payment = buildJsonObject { put("order", "o-1") }

    private suspend fun List<Tool>.callText(call: ToolCall): String =
        asUnmanagedPort(Unit, "run-1").call(call, step = 0, index = 0).text

    private fun approvalTool(
        principal: (ToldPinPayment, Unit) -> String = { _, _ -> "alice" },
    ): Tool = ToolsBuilder<Unit>().apply {
        writeTool<ToldPinPayment>(
            "pay", "Pay an order",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { input, _ -> "pay:${input.order}" },
            approval = requireApproval<ToldPinPayment>(
                principal = principal,
                tenant = { _, _ -> "acme" },
                domainVersion = { input, _ -> "${input.order}@1" },
                approvers = { _, by -> by == "bob" },
                expiresIn = 30.minutes,
            ),
        ) { _, _, _ -> "paid" }
    }.build().single()

    @Test
    fun `oversized provider arguments name their length and the limit`() = runTest {
        val call = ToolCall("c1", "pay", JsonObject(emptyMap())).withArgumentsJson("x".repeat(1_048_577))
        assertEquals(
            "provider sent 1048577 characters of arguments, over the limit of 1048576 (KAIT-E142)",
            call.argumentsError,
        )
        val tools = ToolsBuilder<Unit>().apply {
            externalTool("pay", "Pay", schema, writes = false) { _, _, _ -> "paid" }
        }.build()
        assertEquals(
            "Error: Arguments for tool 'pay' were not valid JSON (provider sent 1048577 characters of arguments, " +
                "over the limit of 1048576 (KAIT-E142)), so the tool was not executed. Call the tool again with " +
                "arguments matching its schema.",
            tools.callText(call),
        )
        val parsed = ToolCall("c2", "pay", buildJsonObject { put("order", "x".repeat(1_048_576)) })
        assertEquals(
            "the model sent over 1048576 characters of arguments, over the limit of 1048576 (KAIT-E142)",
            parsed.withinArgumentLimits().argumentsError,
        )
    }

    @Test
    fun `unknown tool with more than fifty tools names fifty and the rest`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            for (number in 1..51) {
                externalTool("tool_$number", "Tool $number", schema, writes = false) { _, _, _ -> "ran" }
            }
        }.build()
        val named = (1..50).joinToString { "tool_$it" }
        assertEquals(
            "Error: Unknown tool 'missing'. Tools you can call: $named and 1 more.",
            tools.callText(ToolCall("c1", "missing", JsonObject(emptyMap()))),
        )
    }

    @Test
    fun `approval tool on an unmanaged port says how to run the turn`() = runTest {
        assertEquals(
            "Error: KAIT-E135: Tool 'pay' needs a person's approval (declared with requireApproval), and an " +
                "unmanaged tool port cannot pause for one, so it did not run. Run the turn with " +
                "agent.start(message, context, runId, conversationId, owner), which returns Turn.AwaitingApproval " +
                "when it pauses, and continue it with agent.resume(runId, context, owner, decisions), owner = " +
                "TurnOwner(principal, tenant) from the authenticated session; in a run scope, call the tool with " +
                "callAfterApproval.",
            listOf(approvalTool()).callText(ToolCall("c1", "pay", payment)),
        )
    }

    @Test
    fun `oversized parsed arguments are refused with the smaller arguments sentence`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            externalTool("pay", "Pay", schema, writes = false) { _, _, _ -> "paid" }
        }.build()
        val call = ToolCall("c1", "pay", buildJsonObject { put("order", "x".repeat(1_048_576)) })
        assertEquals(
            "Error: KAIT-E104: Tool 'pay' was not run: the call has over 1048576 characters of arguments, over " +
                "the limit of 1048576 (KAIT-E142). Send smaller arguments.",
            tools.callText(call),
        )
    }

    @Test
    fun `a failing idempotency key derivation withholds its details`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            writeTool<ToldPinPayment>(
                "pay", "Pay an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> error("order id missing") },
            ) { _, _, _ -> "paid" }
        }.build()
        assertEquals(
            "Error: KAIT-E104: Tool 'pay' could not derive its idempotency key; the details are kept from the " +
                "model. Try another way, or tell the user it failed.",
            tools.callText(ToolCall("c1", "pay", payment)),
        )
    }

    @Test
    fun `a failing limit derivation withholds its details`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            writeTool<ToldPinPayment>(
                "pay", "Pay an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
                limits = listOf(
                    limitTotal<ToldPinPayment>(
                        max = 100,
                        key = { _, _ -> "pay-total" },
                        amount = { _, _ -> error("amount missing") },
                    ),
                ),
            ) { _, _, _ -> "paid" }
        }.build()
        assertEquals(
            "Error: KAIT-E104: Tool 'pay' could not derive what this call counts toward its limits; the details " +
                "are kept from the model. Try another way, or tell the user it failed.",
            tools.callText(ToolCall("c1", "pay", payment)),
        )
    }

    @Test
    fun `a failing approval binding derivation withholds its details`() = runTest {
        val tool = approvalTool(principal = { _, _ -> error("principal missing") })
        assertEquals(
            "Error: KAIT-E104: Tool 'pay' could not derive the approval binding of this call; the details are " +
                "kept from the model. Try another way, or tell the user it failed.",
            listOf(tool).callText(ToolCall("c1", "pay", payment)),
        )
    }

    @Test
    fun `an approval given for another call is denied by name`() = runTest {
        val waiting = assertIs<ToolAdmission.NeedsApproval>(approvalTool().admit(payment, Unit))
        val record = ApprovalRecord(
            approvalId = "approval-1",
            binding = ApprovalBinding(
                runId = "run-1",
                step = StepKey("step-1", 0),
                toolName = "pay",
                argumentsHash = canonicalArgumentsHash(buildJsonObject { put("order", "o-2") }),
                principal = "alice",
                tenant = "acme",
                domainVersion = "o-1@1",
            ),
            expiresAt = Instant.parse("2026-12-29T01:00:00Z"),
            state = ApprovalState.Approved,
            decidedBy = "bob",
            decidedAt = Instant.parse("2026-12-29T00:30:00Z"),
        )
        val denied = assertIs<ToolAdmission.Denied>(
            waiting.admitWith(record, Instant.parse("2026-12-29T00:45:00Z")),
        )
        assertEquals(
            "approval 'approval-1' was given for another call (tool, arguments, principal, tenant or domain version)",
            assertIs<ToolDeniedException>(denied.error).reason,
        )
    }

    @Test
    fun `an expired approval is denied with its expiry`() = runTest {
        val waiting = assertIs<ToolAdmission.NeedsApproval>(approvalTool().admit(payment, Unit))
        val record = ApprovalRecord(
            approvalId = "approval-1",
            binding = ApprovalBinding(
                runId = "run-1",
                step = StepKey("step-1", 0),
                toolName = "pay",
                argumentsHash = canonicalArgumentsHash(payment),
                principal = "alice",
                tenant = "acme",
                domainVersion = "o-1@1",
            ),
            expiresAt = Instant.parse("2026-12-29T01:00:00Z"),
            state = ApprovalState.Approved,
            decidedBy = "bob",
            decidedAt = Instant.parse("2026-12-29T00:30:00Z"),
        )
        val denied = assertIs<ToolAdmission.Denied>(
            waiting.admitWith(record, Instant.parse("2026-12-29T01:00:00Z")),
        )
        assertEquals(
            "approval 'approval-1' expired at 2026-12-29T01:00:00Z",
            assertIs<ToolDeniedException>(denied.error).reason,
        )
    }

    @Test
    fun `a failing allow check fails closed for read write and external tools`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            readTool<ToldPinPayment>(
                "look", "Look at an order",
                allow = { _, _ -> error("check down") },
            ) { _, _ -> "seen" }
            writeTool<ToldPinPayment>(
                "pay", "Pay an order",
                allow = { _, _ -> error("check down") },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
            ) { _, _, _ -> "paid" }
            externalTool(
                "send", "Send an order", schema,
                allow = { _, _ -> error("check down") },
                repeat = WriteRepeat.NewWrite,
            ) { _, _, _ -> "sent" }
        }.build()
        assertEquals(
            "Error: tool call denied: allow check failed; tools fail closed",
            tools.callText(ToolCall("c1", "look", payment)),
        )
        assertEquals(
            "Error: tool call denied: allow check failed; write tools fail closed",
            tools.callText(ToolCall("c2", "pay", payment)),
        )
        assertEquals(
            "Error: tool call denied: allow check failed; external tools fail closed",
            tools.callText(ToolCall("c3", "send", payment)),
        )
    }

    @Test
    fun `a limit amount out of range names the range`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            writeTool<ToldPinPayment>(
                "pay", "Pay an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.order}" },
                limits = listOf(
                    limitTotal<ToldPinPayment>(
                        max = 100,
                        key = { _, _ -> "pay-total" },
                        amount = { _, _ -> -1 },
                    ),
                ),
            ) { _, _, _ -> "paid" }
        }.build()
        assertEquals(
            "Error: KAIT-E104: Tool 'pay' was not run: the call counts -1 toward a limit, and a call counts a " +
                "whole number from 0 to 9007199254740992. Send an amount in that range.",
            tools.callText(ToolCall("c1", "pay", payment)),
        )
    }

    @Test
    fun `a structured reply without a JSON object says so`() {
        val rejected = assertIs<StructuredCheck.Rejected>(
            StructuredOutput(serializer<ToldPinQuote>()).check("no object here"),
        )
        assertEquals("no JSON object found in the reply", rejected.error)
        assertTrue(rejected.kind == StructuredOutputFailure.Parse)
    }

    @Test
    fun `a decoder failure without a message falls back to the fixed sentence`() {
        val output = StructuredOutput(serializer<ToldPinQuote>()) { throw IllegalStateException() }
        val rejected = assertIs<StructuredCheck.Rejected>(output.check("""{"amount":1}"""))
        assertEquals("the reply could not be decoded", rejected.error)
    }
}
