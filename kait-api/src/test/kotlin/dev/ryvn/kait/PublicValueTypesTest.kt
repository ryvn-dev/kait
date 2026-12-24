@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PublicValueTypesTest {
    private val messages = listOf<Message>(Message.User("hi"))

    @Test
    fun `AgentState keeps value semantics and each with function changes one field`() {
        val base = AgentState(messages, step = 1, usage = Usage(1, 2))
        assertValueContract(
            base,
            same = AgentState(listOf(Message.User("hi")), 1, Usage(1, 2)),
            variants = mapOf(
                "messages" to base.withMessages(emptyList()),
                "step" to base.withStep(2),
                "usage" to base.withUsage(Usage(3, 4)),
            ),
        )
    }

    @Test
    fun `AgentResult keeps value semantics and each with function changes one field`() {
        val base = AgentResult("done", messages, Usage(1, 2), FinishReason.Stop).withRunId("run-1").withProviderAttempts(1)
        val call = RunToolCall("run-1", StepKey("tool-call:0:0", 0), "pay", writes = true, ToolCallOutcome.Completed, handlerCalled = true)
        assertValueContract(
            base,
            same = AgentResult("done", listOf(Message.User("hi")), Usage(1, 2), FinishReason.Stop)
                .withRunId("run-1")
                .withProviderAttempts(1),
            variants = mapOf(
                "text" to base.withText("other"),
                "messages" to base.withMessages(emptyList()),
                "usage" to base.withUsage(Usage(3, 4)),
                "finishReason" to base.withFinishReason(FinishReason.Length),
                "runId" to base.withRunId("run-2"),
                "providerAttempts" to base.withProviderAttempts(2),
                "toolCalls" to base.withToolCalls(listOf(call)),
                "allToolCallsRecorded" to base.withAllToolCallsRecorded(true),
            ),
        )
    }

    @Test
    fun `StructuredResult keeps value semantics and each with function changes one field`() {
        val base = StructuredResult("value", Usage(1, 2)).withRunId("run-1")
        assertValueContract(
            base,
            same = StructuredResult("value", Usage(1, 2)).withRunId("run-1"),
            variants = mapOf(
                "value" to base.withValue("other"),
                "usage" to base.withUsage(Usage(3, 4)),
                "runId" to base.withRunId("run-2"),
            ),
        )
    }

    private class NamedModel(val name: String) : ChatModel {
        override suspend fun complete(request: ModelRequest): ModelResponse = ModelResponse(Message.Assistant(name))
        override fun stream(request: ModelRequest): Flow<ModelChunk> = emptyFlow()
    }

    private val call = ToolCall("call_1", "lookup", JsonObject(emptyMap()))
    private val schema = JsonObject(mapOf("type" to JsonPrimitive("object")))

    @Test
    fun `ModelRequest keeps value semantics and each with function changes one field`() {
        val model = NamedModel("a")
        val base = ModelRequest(model, messages)
            .withTools(listOf(ToolSpec("t", "tool", schema)))
            .withStep(1)
            .withTemperature(0.5)
            .withResponseSchema(schema, "Out")
        assertValueContract(
            base,
            same = ModelRequest(model, listOf(Message.User("hi")))
                .withTools(listOf(ToolSpec("t", "tool", schema)))
                .withStep(1)
                .withTemperature(0.5)
                .withResponseSchema(schema, "Out"),
            variants = mapOf(
                "model" to base.withModel(NamedModel("b")),
                "messages" to base.withMessages(emptyList()),
                "tools" to base.withTools(emptyList()),
                "step" to base.withStep(2),
                "temperature" to base.withTemperature(null),
                "responseSchema" to base.withResponseSchema(JsonObject(emptyMap()), "Out"),
                "responseSchemaName" to base.withResponseSchema(schema, "Other"),
            ),
        )
    }

    @Test
    fun `ModelResponse keeps value semantics and each with function changes one field`() {
        val base = ModelResponse(Message.Assistant("ok"), Usage(1, 2), FinishReason.Stop).withRefusal("no")
        assertValueContract(
            base,
            same = ModelResponse(Message.Assistant("ok"), Usage(1, 2), FinishReason.Stop).withRefusal("no"),
            variants = mapOf(
                "message" to base.withMessage(Message.Assistant("other")),
                "usage" to base.withUsage(null),
                "finishReason" to base.withFinishReason(FinishReason.Length),
                "refusal" to base.withRefusal(null),
            ),
        )
    }

    @Test
    fun `ModelChunk keeps value semantics and each with function changes one field`() {
        val base = ModelChunk("t", listOf(call), Usage(1, 2), FinishReason.Stop).withRefusalDelta("no")
        assertValueContract(
            base,
            same = ModelChunk("t", listOf(call), Usage(1, 2), FinishReason.Stop).withRefusalDelta("no"),
            variants = mapOf(
                "textDelta" to base.withTextDelta("u"),
                "toolCalls" to base.withToolCalls(emptyList()),
                "usage" to base.withUsage(null),
                "finishReason" to base.withFinishReason(null),
                "refusalDelta" to base.withRefusalDelta(null),
            ),
        )
    }

    @Test
    fun `ToolResult keeps value semantics and each with function changes one field`() {
        val base = ToolResult("call_1", "ok")
        assertValueContract(
            base,
            same = ToolResult("call_1", "ok", isError = false),
            variants = mapOf(
                "toolCallId" to base.withToolCallId("call_2"),
                "content" to base.withText("other"),
                "isError" to base.withIsError(true).withOutcome(ToolCallOutcome.Completed),
                "outcome" to base.withOutcome(ToolCallOutcome.Unknown),
            ),
        )
    }

    @Test
    fun `ToolResult derives its outcome from isError`() {
        kotlin.test.assertEquals(ToolCallOutcome.Completed, ToolResult("call_1", "ok").outcome)
        kotlin.test.assertEquals(ToolCallOutcome.Failed, ToolResult("call_1", "boom", isError = true).outcome)
    }

    @Test
    fun `Usage keeps value semantics and each with function changes one field`() {
        val base = Usage(1, 2)
        assertValueContract(
            base,
            same = Usage(inputTokens = 1, outputTokens = 2),
            variants = mapOf(
                "inputTokens" to base.withInputTokens(3),
                "outputTokens" to base.withOutputTokens(4),
            ),
        )
        kotlin.test.assertEquals(Usage(0, 0), Usage())
        kotlin.test.assertEquals(Usage(4, 6), base + Usage(3, 4))
    }

    @Test
    fun `TokenPricing keeps value semantics and each with function changes one field`() {
        val base = TokenPricing(inputPerMillionTokens = 2.0, outputPerMillionTokens = 4.0)
        assertValueContract(
            base,
            same = TokenPricing(2.0, 4.0),
            variants = mapOf(
                "inputPerMillionTokens" to base.withInputPerMillionTokens(3.0),
                "outputPerMillionTokens" to base.withOutputPerMillionTokens(5.0),
            ),
        )
        kotlin.test.assertFailsWith<IllegalArgumentException> { base.withInputPerMillionTokens(-1.0) }
    }

    @Test
    fun `ToolSpec keeps value semantics and each with function changes one field`() {
        val base = ToolSpec("lookup", "Lookup", schema)
        assertValueContract(
            base,
            same = ToolSpec("lookup", "Lookup", JsonObject(schema)),
            variants = mapOf(
                "name" to base.withName("search"),
                "description" to base.withDescription("Search"),
                "parameters" to base.withParameters(JsonObject(emptyMap())),
            ),
        )
    }

    @Test
    fun `ToolResult withIsError derives the outcome unless another outcome was set`() {
        val ok = ToolResult("call_1", "ok")
        kotlin.test.assertEquals(ToolCallOutcome.Failed, ok.withIsError(true).outcome)
        kotlin.test.assertEquals(ToolCallOutcome.Completed, ok.withIsError(true).withIsError(false).outcome)
        kotlin.test.assertEquals(ToolCallOutcome.Completed, ToolResult("call_1", "boom", isError = true).withIsError(false).outcome)
        for (kept in listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Rejected, ToolCallOutcome.Cancelled)) {
            kotlin.test.assertEquals(kept, ok.withOutcome(kept).withIsError(true).outcome)
            kotlin.test.assertEquals(kept, ok.withOutcome(kept).withIsError(true).withIsError(false).outcome)
        }
    }

    @Test
    fun `messages keep value semantics and each with function changes one field`() {
        assertValueContract(Message.System("be brief"), same = Message.System("be brief"), variants = mapOf("text" to Message.System("other")))

        val user = Message.User("hi", listOf(TextContentPart("hi")))
        assertValueContract(
            user,
            same = Message.User("hi", listOf(TextContentPart("hi"))),
            variants = mapOf("text" to user.withText("other"), "parts" to user.withParts(emptyList())),
        )

        val assistant = Message.Assistant("ok", listOf(call), listOf(TextContentPart("ok")))
        assertValueContract(
            assistant,
            same = Message.Assistant("ok", listOf(ToolCall("call_1", "lookup", JsonObject(emptyMap()))), listOf(TextContentPart("ok"))),
            variants = mapOf(
                "text" to assistant.withText("other"),
                "toolCalls" to assistant.withToolCalls(emptyList()),
                "parts" to assistant.withParts(emptyList()),
            ),
        )

        val output = Message.ToolOutput("call_1", "ok", toolName = "lookup")
        assertValueContract(
            output,
            same = Message.ToolOutput("call_1", "ok", isError = false, toolName = "lookup"),
            variants = mapOf(
                "toolCallId" to output.withToolCallId("call_2"),
                "text" to output.withText("other"),
                "isError" to output.withIsError(true),
                "toolName" to output.withToolName(null),
                "parts" to output.withParts(listOf(TextContentPart("more"))),
            ),
        )
    }

    @Test
    fun `ToolCall keeps value semantics and each with function changes one field`() {
        val base = call.withArgumentsError("bad json")
        assertValueContract(
            base,
            same = ToolCall("call_1", "lookup", JsonObject(emptyMap()), "bad json"),
            variants = mapOf(
                "id" to base.withId("call_2"),
                "name" to base.withName("search"),
                "arguments" to base.withArguments(schema),
                "argumentsError" to base.withArgumentsError(null),
            ),
        )
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `event with functions change one field and return an unstamped event`() {
        val stamper = AgentEventStamper("run-1")
        val started = stamper.stamp(AgentEvent.ToolStarted("call_1", "lookup", schema)) as AgentEvent.ToolStarted
        val finished = stamper.stamp(AgentEvent.ToolFinished("call_1", "lookup", "ok", false)) as AgentEvent.ToolFinished
        val custom = stamper.stamp(AgentEvent.Custom("acme.progress", schema)) as AgentEvent.Custom
        val completed = stamper.stamp(AgentEvent.Completed("done", Usage(1, 2), FinishReason.Stop)) as AgentEvent.Completed
        val empty = JsonObject(emptyMap())
        val changed = listOf(
            started.withId("call_2") to AgentEvent.ToolStarted("call_2", "lookup", schema),
            started.withName("search") to AgentEvent.ToolStarted("call_1", "search", schema),
            started.withArguments(empty) to AgentEvent.ToolStarted("call_1", "lookup", empty),
            finished.withId("call_2") to AgentEvent.ToolFinished("call_2", "lookup", "ok", false),
            finished.withName("search") to AgentEvent.ToolFinished("call_1", "search", "ok", false),
            finished.withResult("other") to AgentEvent.ToolFinished("call_1", "lookup", "other", false),
            finished.withIsError(true) to AgentEvent.ToolFinished("call_1", "lookup", "ok", true, ToolCallOutcome.Failed),
            finished.withOutcome(ToolCallOutcome.Unknown) to
                AgentEvent.ToolFinished("call_1", "lookup", "ok", false, ToolCallOutcome.Unknown),
            finished.withOutcome(ToolCallOutcome.Unknown).withIsError(true) to
                AgentEvent.ToolFinished("call_1", "lookup", "ok", true, ToolCallOutcome.Unknown),
            custom.withType("acme.other") to AgentEvent.Custom("acme.other", schema),
            custom.withPayload(empty) to AgentEvent.Custom("acme.progress", empty),
            completed.withText("other") to AgentEvent.Completed("other", Usage(1, 2), FinishReason.Stop),
            completed.withUsage(Usage(3, 4)) to AgentEvent.Completed("done", Usage(3, 4), FinishReason.Stop),
            completed.withFinishReason(FinishReason.Length) to AgentEvent.Completed("done", Usage(1, 2), FinishReason.Length),
        )
        for ((copy, expected) in changed) {
            kotlin.test.assertEquals(expected, copy)
            kotlin.test.assertEquals(expected.toString(), copy.toString())
            kotlin.test.assertEquals("", copy.runId, "$copy")
            kotlin.test.assertEquals("", copy.eventId, "$copy")
            kotlin.test.assertEquals(0L, copy.sequence, "$copy")
        }
        kotlin.test.assertEquals(
            listOf("run-1:0", "run-1:1", "run-1:2", "run-1:3"),
            listOf(started, finished, custom, completed).map { it.eventId },
        )
    }

    @Test
    fun `ToolRetryPolicy Transient keeps value semantics and each with function changes one field`() {
        val base = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 200.milliseconds)
        assertValueContract(
            base,
            same = ToolRetryPolicy.Transient(),
            variants = mapOf(
                "maxAttempts" to base.withMaxAttempts(4),
                "initialBackoff" to base.withInitialBackoff(1.seconds),
            ),
        )
        kotlin.test.assertFailsWith<IllegalArgumentException> { base.withMaxAttempts(1) }
    }

    @Test
    fun `one-field decisions and parts keep value semantics`() {
        assertValueContract(ToolDecision.Deny("no"), same = ToolDecision.Deny("no"), variants = mapOf("reason" to ToolDecision.Deny("later")))
        assertValueContract(TextContentPart("hi"), same = TextContentPart("hi"), variants = mapOf("text" to TextContentPart("other")))
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `execution store records keep value semantics and each with function changes one field`() {
        val step = StepKey("book", 1)
        val other = StepKey("book", 2)
        val json = JsonPrimitive("a")
        val changedJson = JsonPrimitive("b")

        val snapshot = RunSnapshot("run-1", RunStatus.Running, json, 1)
        assertValueContract(
            snapshot,
            same = RunSnapshot("run-1", RunStatus.Running, JsonPrimitive("a"), 1),
            variants = mapOf(
                "runId" to snapshot.withRunId("run-2"),
                "status" to snapshot.withStatus(RunStatus.Finished),
                "state" to snapshot.withState(changedJson),
                "version" to snapshot.withVersion(2),
            ),
        )

        val started = StepRecord.Started(step, json, 1)
        assertValueContract(
            started,
            same = StepRecord.Started(StepKey("book", 1), JsonPrimitive("a"), 1),
            variants = mapOf(
                "step" to started.withStep(other),
                "intent" to started.withIntent(changedJson),
                "runVersion" to started.withRunVersion(2),
                "startedAt" to started.withStartedAt(java.time.Instant.parse("2026-01-01T00:00:00Z")),
            ),
        )
        val completed = StepRecord.Completed(step, json, json, 1)
        assertValueContract(
            completed,
            same = StepRecord.Completed(StepKey("book", 1), JsonPrimitive("a"), JsonPrimitive("a"), 1),
            variants = mapOf(
                "step" to completed.withStep(other),
                "intent" to completed.withIntent(null),
                "result" to completed.withResult(changedJson),
                "runVersion" to completed.withRunVersion(2),
            ),
        )
        val failed = StepRecord.Failed(step, json, json, 1)
        assertValueContract(
            failed,
            same = StepRecord.Failed(StepKey("book", 1), JsonPrimitive("a"), JsonPrimitive("a"), 1),
            variants = mapOf(
                "step" to failed.withStep(other),
                "intent" to failed.withIntent(null),
                "error" to failed.withError(changedJson),
                "runVersion" to failed.withRunVersion(2),
            ),
        )

        val binding = ApprovalBinding("run-1", step, "book", "sha256:a", "alice", "acme", "quote-7")
        assertValueContract(
            binding,
            same = ApprovalBinding("run-1", StepKey("book", 1), "book", "sha256:a", "alice", "acme", "quote-7"),
            variants = mapOf(
                "runId" to binding.withRunId("run-2"),
                "step" to binding.withStep(other),
                "toolName" to binding.withToolName("cancel"),
                "argumentsHash" to binding.withArgumentsHash("sha256:b"),
                "principal" to binding.withPrincipal("bob"),
                "tenant" to binding.withTenant("other"),
                "domainVersion" to binding.withDomainVersion("quote-8"),
            ),
        )

        val at = java.time.Instant.parse("2027-01-01T00:00:00Z")
        val approval = ApprovalRecord("ap-1", binding, at, ApprovalState.Approved, "carol", at)
        assertValueContract(
            approval,
            same = ApprovalRecord("ap-1", binding, at, ApprovalState.Approved, "carol", at),
            variants = mapOf(
                "approvalId" to approval.withApprovalId("ap-2"),
                "binding" to approval.withBinding(binding.withTenant("other")),
                "expiresAt" to approval.withExpiresAt(at.plusSeconds(60)),
                "state" to approval.withState(ApprovalState.Denied),
                "decidedBy" to approval.withDecidedBy(null),
                "decidedAt" to approval.withDecidedAt(null),
                "editedArguments" to approval.withEditedArguments(kotlinx.serialization.json.buildJsonObject { put("hotel", JsonPrimitive("h-2")) }),
                "note" to approval.withNote("Asked the front desk."),
            ),
        )

        val stop = StopRequest("stop-1", "ada", "wrong customer", false, at, false)
        assertValueContract(
            stop,
            same = StopRequest("stop-1", "ada", "wrong customer", false, at, false),
            variants = mapOf(
                "id" to stop.withId("stop-2"),
                "by" to stop.withBy("bob"),
                "reason" to stop.withReason(null),
                "resumable" to stop.withResumable(true),
                "requestedAt" to stop.withRequestedAt(at.plusSeconds(1)),
                "seen" to stop.withSeen(true),
            ),
        )

        val stored = StoredRun(snapshot, listOf(started), listOf(approval))
        assertValueContract(
            stored,
            same = StoredRun(snapshot, listOf(started), listOf(approval)),
            variants = mapOf(
                "run" to stored.withRun(snapshot.withVersion(2)),
                "steps" to stored.withSteps(emptyList()),
                "approvals" to stored.withApprovals(emptyList()),
            ),
        )
    }

    @Test
    fun `ToolCallRequest keeps value semantics and each with function changes one field`() {
        val tool = Tool("lookup", "Lookup", schema, execute = { _, _, _ -> ToolContent("ok") })
        val base = ToolCallRequest(call, tool).withRunId("run-1").withDeclaredIdempotencyKey("k").withOperationId("run-1:0:0")
        assertValueContract(
            base,
            same = ToolCallRequest(ToolCall("call_1", "lookup", JsonObject(emptyMap())), tool)
                .withRunId("run-1")
                .withDeclaredIdempotencyKey("k")
                .withOperationId("run-1:0:0"),
            variants = mapOf(
                "call" to base.withCall(ToolCall("call_2", "lookup", JsonObject(emptyMap()))),
                "tool" to base.withTool(Tool("lookup", "Lookup", schema, execute = { _, _, _ -> ToolContent("ok") })),
                "runId" to base.withRunId("run-2"),
                "declaredIdempotencyKey" to base.withDeclaredIdempotencyKey(null),
                "operationId" to base.withOperationId("run-1:0:1"),
            ),
        )
    }
}
