package dev.ryvn.kait.ktor

import dev.ryvn.kait.Usage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test

class ChatDtoValueTest {
    @Test
    fun `ChatRequest keeps value semantics and each with function changes one field`() {
        val base = ChatRequest("hi", "c-1")
        assertValueContract(
            base,
            same = ChatRequest(message = "hi", conversationId = "c-1"),
            variants = mapOf(
                "message" to base.withMessage("other"),
                "conversationId" to base.withConversationId(null),
            ),
        )
    }

    @Test
    fun `ChatResponse compares by value over every field`() {
        val base = ChatResponse("hi", "STOP", Usage(1, 2), "run-1", "run-1:0", 1, 2)
        assertValueContract(
            base,
            same = ChatResponse("hi", "STOP", Usage(1, 2), "run-1", "run-1:0", 1, 2),
            variants = mapOf(
                "text" to ChatResponse("other", "STOP", Usage(1, 2), "run-1", "run-1:0", 1, 2),
                "finishReason" to ChatResponse("hi", "LENGTH", Usage(1, 2), "run-1", "run-1:0", 1, 2),
                "usage" to ChatResponse("hi", "STOP", null, "run-1", "run-1:0", 1, 2),
                "runId" to ChatResponse("hi", "STOP", Usage(1, 2), "run-2", "run-1:0", 1, 2),
                "eventId" to ChatResponse("hi", "STOP", Usage(1, 2), "run-1", "run-1:1", 1, 2),
                "sequence" to ChatResponse("hi", "STOP", Usage(1, 2), "run-1", "run-1:0", 2, 2),
                "schemaVersion" to ChatResponse("hi", "STOP", Usage(1, 2), "run-1", "run-1:0", 1, 3),
            ),
        )
    }

    @Test
    fun `KaitError and KaitErrorResponse compare by value over every field`() {
        val base = KaitError("rate_limited", "slow down", true, "KAIT-E301")
        assertValueContract(
            base,
            same = KaitError("rate_limited", "slow down", true, "KAIT-E301"),
            variants = mapOf(
                "type" to KaitError("other", "slow down", true, "KAIT-E301"),
                "message" to KaitError("rate_limited", "other", true, "KAIT-E301"),
                "retryable" to KaitError("rate_limited", "slow down", false, "KAIT-E301"),
                "code" to KaitError("rate_limited", "slow down", true, null),
                "runId" to KaitError("rate_limited", "slow down", true, "KAIT-E301", "run-1"),
                "why" to KaitError("rate_limited", "slow down", true, "KAIT-E301", why = "no_check"),
                "since" to KaitError("rate_limited", "slow down", true, "KAIT-E301", since = "2020-01-05T10:00:00Z"),
            ),
        )
        assertValueContract(
            KaitErrorResponse(base),
            same = KaitErrorResponse(KaitError("rate_limited", "slow down", true, "KAIT-E301")),
            variants = mapOf("error" to KaitErrorResponse(KaitError("other", "slow down", true, "KAIT-E301"))),
        )
    }

    @Test
    fun `ChatTokenEvent compares by value over every field`() {
        val base = ChatTokenEvent("he", "run-1", "run-1:0", 1, 2)
        assertValueContract(
            base,
            same = ChatTokenEvent("he", "run-1", "run-1:0", 1, 2),
            variants = mapOf(
                "text" to ChatTokenEvent("lo", "run-1", "run-1:0", 1, 2),
                "runId" to ChatTokenEvent("he", "run-2", "run-1:0", 1, 2),
                "eventId" to ChatTokenEvent("he", "run-1", "run-1:1", 1, 2),
                "sequence" to ChatTokenEvent("he", "run-1", "run-1:0", 2, 2),
                "schemaVersion" to ChatTokenEvent("he", "run-1", "run-1:0", 1, 3),
            ),
        )
    }

    @Test
    fun `ChatToolStartedEvent compares by value over every field`() {
        val arguments = buildJsonObject { put("city", "Taipei") }
        val base = ChatToolStartedEvent("c1", "lookup", arguments, "run-1", "run-1:0", 1, 2)
        assertValueContract(
            base,
            same = ChatToolStartedEvent("c1", "lookup", buildJsonObject { put("city", "Taipei") }, "run-1", "run-1:0", 1, 2),
            variants = mapOf(
                "id" to ChatToolStartedEvent("c2", "lookup", arguments, "run-1", "run-1:0", 1, 2),
                "name" to ChatToolStartedEvent("c1", "other", arguments, "run-1", "run-1:0", 1, 2),
                "arguments" to ChatToolStartedEvent("c1", "lookup", JsonObject(emptyMap()), "run-1", "run-1:0", 1, 2),
                "runId" to ChatToolStartedEvent("c1", "lookup", arguments, "run-2", "run-1:0", 1, 2),
                "eventId" to ChatToolStartedEvent("c1", "lookup", arguments, "run-1", "run-1:1", 1, 2),
                "sequence" to ChatToolStartedEvent("c1", "lookup", arguments, "run-1", "run-1:0", 2, 2),
                "schemaVersion" to ChatToolStartedEvent("c1", "lookup", arguments, "run-1", "run-1:0", 1, 3),
            ),
        )
    }

    @Test
    fun `ChatToolFinishedEvent compares by value over every field`() {
        fun event(
            id: String = "c1",
            name: String = "lookup",
            result: String? = "Sunny",
            isError: Boolean = false,
            outcome: String = "Completed",
            runId: String = "run-1",
            eventId: String = "run-1:0",
            sequence: Long = 1,
            schemaVersion: Int = 2,
        ) = ChatToolFinishedEvent(id, name, result, isError, outcome, runId, eventId, sequence, schemaVersion)
        assertValueContract(
            event(),
            same = event(),
            variants = mapOf(
                "id" to event(id = "c2"),
                "name" to event(name = "other"),
                "result" to event(result = null),
                "isError" to event(isError = true),
                "outcome" to event(outcome = "Unknown"),
                "runId" to event(runId = "run-2"),
                "eventId" to event(eventId = "run-1:1"),
                "sequence" to event(sequence = 2),
                "schemaVersion" to event(schemaVersion = 3),
            ),
        )
    }
}
