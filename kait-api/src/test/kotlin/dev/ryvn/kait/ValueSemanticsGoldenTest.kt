@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Pins equals, hashCode and toString of public value types, so a change of class shape cannot change them. */
class ValueSemanticsGoldenTest {
    private val city = buildJsonObject { put("city", "Taipei") }
    private val call = ToolCall("call_1", "lookup", city)

    private fun <T : Any> assertPinned(base: T, same: T, printed: String, variants: List<T>) {
        assertNotSame(base, same)
        assertEquals(base, same)
        assertEquals(same, base)
        assertEquals(base.hashCode(), same.hashCode())
        assertEquals(printed, base.toString())
        assertEquals(printed, same.toString())
        assertFalse(base.equals(null))
        assertNotEquals<Any>(base, printed)
        for (variant in variants) {
            assertNotEquals(base, variant, "$variant")
            assertNotEquals(variant, base, "$variant")
        }
    }

    @Test
    fun `messages and tool calls compare and print by their fields`() {
        assertPinned(Message.System("be brief"), Message.System("be brief"), "System(text=be brief)", listOf(Message.System("other")))
        assertPinned(
            Message.User("hi", listOf(TextContentPart("hi"))),
            Message.User("hi", listOf(TextContentPart("hi"))),
            "User(text=hi, parts=[TextContentPart(text=hi)])",
            listOf(Message.User("hi"), Message.User("other", listOf(TextContentPart("hi")))),
        )
        assertPinned(
            Message.Assistant("ok", listOf(call)),
            Message.Assistant("ok", listOf(ToolCall("call_1", "lookup", city))),
            "Assistant(text=ok, toolCalls=[ToolCall(id=call_1, name=lookup, arguments={\"city\":\"Taipei\"}, argumentsError=null)], parts=[])",
            listOf(
                Message.Assistant("other", listOf(call)),
                Message.Assistant("ok"),
                Message.Assistant("ok", listOf(call), listOf(TextContentPart("ok"))),
            ),
        )
        assertPinned(
            Message.ToolOutput("call_1", "Sunny", toolName = "lookup"),
            Message.ToolOutput("call_1", "Sunny", false, "lookup"),
            "ToolOutput(toolCallId=call_1, text=Sunny, isError=false, toolName=lookup)",
            listOf(
                Message.ToolOutput("call_2", "Sunny", toolName = "lookup"),
                Message.ToolOutput("call_1", "Rain", toolName = "lookup"),
                Message.ToolOutput("call_1", "Sunny", isError = true, toolName = "lookup"),
                Message.ToolOutput("call_1", "Sunny"),
            ),
        )
        assertPinned(
            call,
            ToolCall("call_1", "lookup", buildJsonObject { put("city", "Taipei") }, null),
            "ToolCall(id=call_1, name=lookup, arguments={\"city\":\"Taipei\"}, argumentsError=null)",
            listOf(
                ToolCall("call_2", "lookup", city),
                ToolCall("call_1", "search", city),
                ToolCall("call_1", "lookup", JsonObject(emptyMap())),
                ToolCall("call_1", "lookup", city, "bad json"),
            ),
        )
        assertNotEquals<Message>(Message.User("hi"), Message.Assistant("hi"))
    }

    @Test
    fun `events compare and print by their fields and never by their envelope`() {
        val stamper = AgentEventStamper("run-1")
        val other = AgentEventStamper("run-2")
        val events = listOf(
            Triple(AgentEvent.Token("Hel"), { AgentEvent.Token("Hel") }, "Token(text=Hel)") to
                listOf(AgentEvent.Token("lo")),
            Triple(
                AgentEvent.ToolStarted("call_1", "lookup", city),
                { AgentEvent.ToolStarted("call_1", "lookup", city) },
                "ToolStarted(id=call_1, name=lookup, arguments={\"city\":\"Taipei\"})",
            ) to listOf(
                AgentEvent.ToolStarted("call_2", "lookup", city),
                AgentEvent.ToolStarted("call_1", "search", city),
                AgentEvent.ToolStarted("call_1", "lookup", JsonObject(emptyMap())),
            ),
            Triple(
                AgentEvent.ToolFinished("call_1", "lookup", "Sunny", false),
                { AgentEvent.ToolFinished("call_1", "lookup", "Sunny", false, ToolCallOutcome.Completed) },
                "ToolFinished(id=call_1, name=lookup, result=Sunny, isError=false, outcome=Completed)",
            ) to listOf(
                AgentEvent.ToolFinished("call_2", "lookup", "Sunny", false),
                AgentEvent.ToolFinished("call_1", "search", "Sunny", false),
                AgentEvent.ToolFinished("call_1", "lookup", "Rain", false),
                AgentEvent.ToolFinished("call_1", "lookup", "Sunny", true, ToolCallOutcome.Completed),
                AgentEvent.ToolFinished("call_1", "lookup", "Sunny", false, ToolCallOutcome.Unknown),
            ),
            Triple(
                AgentEvent.Custom("acme.progress", buildJsonObject { put("pct", 50) }),
                { AgentEvent.Custom("acme.progress", buildJsonObject { put("pct", 50) }) },
                "Custom(type=acme.progress, payload={\"pct\":50})",
            ) to listOf(
                AgentEvent.Custom("acme.other", buildJsonObject { put("pct", 50) }),
                AgentEvent.Custom("acme.progress", buildJsonObject { put("pct", 60) }),
            ),
            Triple(
                AgentEvent.Completed("Sunny.", Usage(3, 4), FinishReason.Stop),
                { AgentEvent.Completed("Sunny.", Usage(3, 4), FinishReason.Stop) },
                "Completed(text=Sunny., usage=Usage(inputTokens=3, outputTokens=4), finishReason=Stop)",
            ) to listOf(
                AgentEvent.Completed("Rain.", Usage(3, 4), FinishReason.Stop),
                AgentEvent.Completed("Sunny.", Usage(3, 5), FinishReason.Stop),
                AgentEvent.Completed("Sunny.", Usage(3, 4), FinishReason.Length),
            ),
        )
        for ((pinned, variants) in events) {
            val (base, same, printed) = pinned
            assertPinned(base, same(), printed, variants)
            val stamped = stamper.stamp(same())
            val stampedElsewhere = other.stamp(same())
            assertEquals("run-1", stamped.runId)
            assertPinned(base, stamped, printed, variants)
            assertPinned(stamped, stampedElsewhere, printed, variants)
        }
        assertEquals(ToolCallOutcome.Failed, AgentEvent.ToolFinished("call_1", "lookup", "boom", true).outcome)
        assertEquals(ToolCallOutcome.Completed, AgentEvent.ToolFinished("call_1", "lookup", "ok", false).outcome)
    }

    @Test
    fun `decisions, retry policies and text parts compare and print by their fields`() {
        assertPinned(ToolDecision.Deny("no"), ToolDecision.Deny("no"), "Deny(reason=no)", listOf(ToolDecision.Deny("later")))
        assertPinned(
            ToolRetryPolicy.Transient(),
            ToolRetryPolicy.Transient(3, 200.milliseconds),
            "Transient(maxAttempts=3, initialBackoff=200ms)",
            listOf(ToolRetryPolicy.Transient(4), ToolRetryPolicy.Transient(initialBackoff = 1.seconds)),
        )
        assertFailsWith<IllegalArgumentException> { ToolRetryPolicy.Transient(maxAttempts = 1) }
        assertPinned(TextContentPart("hi"), TextContentPart("hi"), "TextContentPart(text=hi)", listOf(TextContentPart("other")))
    }

    private val book = StepKey("book", 1)
    private val intent = buildJsonObject { put("hotel", "h-1") }
    private val binding = ApprovalBinding("run-1", book, "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@3")
    private val bindingText =
        "ApprovalBinding(runId=run-1, step=StepKey(id=book, version=1), toolName=book_hotel, argumentsHash=sha256:abc, " +
            "principal=alice, tenant=tenant-a, domainVersion=quote-7@3)"
    private val expiry = Instant.parse("2026-01-01T00:10:00Z")
    private val decided = Instant.parse("2026-01-01T00:01:00Z")

    @Test
    fun `execution store records compare and print by their fields`() {
        assertPinned(
            RunSnapshot("run-1", RunStatus.Running, intent, 2),
            RunSnapshot("run-1", RunStatus.Running, buildJsonObject { put("hotel", "h-1") }, 2),
            "RunSnapshot(runId=run-1, status=Running, state={\"hotel\":\"h-1\"}, version=2)",
            listOf(
                RunSnapshot("run-2", RunStatus.Running, intent, 2),
                RunSnapshot("run-1", RunStatus.Waiting, intent, 2),
                RunSnapshot("run-1", RunStatus.Running, JsonPrimitive(1), 2),
                RunSnapshot("run-1", RunStatus.Running, intent, 3),
            ),
        )
        assertPinned(
            StepRecord.Started(book, intent, 2),
            StepRecord.Started(StepKey("book", 1), intent, 2),
            "Started(step=StepKey(id=book, version=1), intent={\"hotel\":\"h-1\"}, runVersion=2, startedAt=null)",
            listOf(
                StepRecord.Started(StepKey("book", 2), intent, 2),
                StepRecord.Started(book, JsonPrimitive(1), 2),
                StepRecord.Started(book, intent, 3),
                StepRecord.Started(book, intent, 2).withStartedAt(Instant.parse("2026-01-01T00:00:00Z")),
            ),
        )
        assertEquals(
            "Started(step=StepKey(id=book, version=1), intent={\"hotel\":\"h-1\"}, runVersion=2, startedAt=2026-01-01T00:00:00Z)",
            StepRecord.Started(book, intent, 2).withStartedAt(Instant.parse("2026-01-01T00:00:00Z")).toString(),
        )
        assertPinned(
            StepRecord.Completed(book, intent, JsonPrimitive("ok"), 3),
            StepRecord.Completed(book, intent, JsonPrimitive("ok"), 3),
            "Completed(step=StepKey(id=book, version=1), intent={\"hotel\":\"h-1\"}, result=\"ok\", runVersion=3)",
            listOf(
                StepRecord.Completed(StepKey("pay", 1), intent, JsonPrimitive("ok"), 3),
                StepRecord.Completed(book, null, JsonPrimitive("ok"), 3),
                StepRecord.Completed(book, intent, JsonPrimitive("no"), 3),
                StepRecord.Completed(book, intent, JsonPrimitive("ok"), 4),
            ),
        )
        assertPinned(
            StepRecord.Failed(book, null, JsonPrimitive("full"), 3),
            StepRecord.Failed(book, null, JsonPrimitive("full"), 3),
            "Failed(step=StepKey(id=book, version=1), intent=null, error=\"full\", runVersion=3)",
            listOf(
                StepRecord.Failed(StepKey("pay", 1), null, JsonPrimitive("full"), 3),
                StepRecord.Failed(book, intent, JsonPrimitive("full"), 3),
                StepRecord.Failed(book, null, JsonPrimitive("gone"), 3),
                StepRecord.Failed(book, null, JsonPrimitive("full"), 4),
            ),
        )
        assertNotEquals<StepRecord>(StepRecord.Completed(book, intent, JsonPrimitive("x"), 3), StepRecord.Failed(book, intent, JsonPrimitive("x"), 3))
        assertPinned(
            binding,
            ApprovalBinding("run-1", StepKey("book", 1), "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@3"),
            bindingText,
            listOf(
                ApprovalBinding("run-2", book, "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@3"),
                ApprovalBinding("run-1", StepKey("book", 2), "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@3"),
                ApprovalBinding("run-1", book, "cancel", "sha256:abc", "alice", "tenant-a", "quote-7@3"),
                ApprovalBinding("run-1", book, "book_hotel", "sha256:def", "alice", "tenant-a", "quote-7@3"),
                ApprovalBinding("run-1", book, "book_hotel", "sha256:abc", "bob", "tenant-a", "quote-7@3"),
                ApprovalBinding("run-1", book, "book_hotel", "sha256:abc", "alice", "tenant-b", "quote-7@3"),
                ApprovalBinding("run-1", book, "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@4"),
            ),
        )
        val record = ApprovalRecord("ap-1", binding, expiry, ApprovalState.Approved, "bob", decided)
        assertPinned(
            record,
            ApprovalRecord("ap-1", binding, expiry, ApprovalState.Approved, "bob", decided),
            "ApprovalRecord(approvalId=ap-1, binding=$bindingText, expiresAt=2026-01-01T00:10:00Z, state=Approved, " +
                "decidedBy=bob, decidedAt=2026-01-01T00:01:00Z, editedArguments=null, note=null)",
            listOf(
                ApprovalRecord("ap-2", binding, expiry, ApprovalState.Approved, "bob", decided),
                ApprovalRecord("ap-1", ApprovalBinding("run-2", book, "book_hotel", "sha256:abc", "alice", "tenant-a", "quote-7@3"), expiry, ApprovalState.Approved, "bob", decided),
                ApprovalRecord("ap-1", binding, decided, ApprovalState.Approved, "bob", decided),
                ApprovalRecord("ap-1", binding, expiry, ApprovalState.Denied, "bob", decided),
                ApprovalRecord("ap-1", binding, expiry, ApprovalState.Approved, null, decided),
                ApprovalRecord("ap-1", binding, expiry, ApprovalState.Approved, "bob", null),
                record.withEditedArguments(intent),
                record.withNote("Asked the front desk."),
            ),
        )
        val snapshot = RunSnapshot("run-1", RunStatus.Waiting, intent, 4)
        val steps = listOf<StepRecord>(StepRecord.Started(book, intent, 2))
        assertPinned(
            StoredRun(snapshot, steps, listOf(record)),
            StoredRun(RunSnapshot("run-1", RunStatus.Waiting, intent, 4), listOf(StepRecord.Started(book, intent, 2)), listOf(record)),
            "StoredRun(run=RunSnapshot(runId=run-1, status=Waiting, state={\"hotel\":\"h-1\"}, version=4), " +
                "steps=[Started(step=StepKey(id=book, version=1), intent={\"hotel\":\"h-1\"}, runVersion=2, startedAt=null)], " +
                "approvals=[ApprovalRecord(approvalId=ap-1, binding=$bindingText, expiresAt=2026-01-01T00:10:00Z, " +
                "state=Approved, decidedBy=bob, decidedAt=2026-01-01T00:01:00Z, editedArguments=null, note=null)])",
            listOf(
                StoredRun(snapshot.let { RunSnapshot(it.runId, it.status, it.state, 5) }, steps, listOf(record)),
                StoredRun(snapshot, emptyList(), listOf(record)),
                StoredRun(snapshot, steps, emptyList()),
            ),
        )
        assertPinned(
            VersionedConversation(listOf(Message.User("hi")), 3),
            VersionedConversation(listOf(Message.User("hi")), 3),
            "VersionedConversation(messages=[User(text=hi, parts=[])], version=3)",
            listOf(VersionedConversation(emptyList(), 3), VersionedConversation(listOf(Message.User("hi")), 4)),
        )
    }
}
