@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.Usage
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class PublicSseApiTest {
    @Test
    fun publicWriterHidesToolPayloadsByDefault() = runTest {
        val chunks = mutableListOf<String>()
        writeAgentSse(
            flowOf(
                AgentEvent.Token("hi"),
                AgentEvent.ToolStarted("c1", "delete", buildJsonObject { put("id", 7) }),
                AgentEvent.ToolFinished(
                    "c1", "delete", "secret result", isError = false,
                    outcome = ToolCallOutcome.Completed,
                ),
                AgentEvent.Completed("hi", Usage(1, 1), FinishReason.Stop),
            ),
            heartbeatInterval = null,
        ) { chunks += it }
        val body = chunks.joinToString("")
        assertTrue("event: token" in body, body)
        assertTrue("event: completed" in body, body)
        assertTrue("\"schemaVersion\":2" in body, body)
        assertTrue("\"sequence\":" in body, body)
        assertTrue("\"runId\":" in body, body)
        assertTrue("\"eventId\":" in body, body)
        assertTrue("secret result" !in body, body)
        assertTrue("\"id\":7" !in body, body)
    }

    @Test
    fun publicErrorMapperMatchesRouteMapping() {
        val (status, body) = kaitHttpError(ToolDeniedException("delete", "no"))
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals("tool_denied", body.error.type)
        assertEquals("KAIT-E114", body.error.code)
        val (unknownStatus, unknownBody) = kaitHttpError(RuntimeException("boom"))
        assertEquals(HttpStatusCode.InternalServerError, unknownStatus)
        assertEquals("internal_error", unknownBody.error.type)
        assertTrue("boom" !in unknownBody.error.message)
    }

    @Test
    fun conversationVersionConflictMapsTo409NotRetryable() {
        val (status, body) = kaitHttpError(
            ConversationVersionConflictException("c1", expectedVersion = 1, actualVersion = 2),
        )
        assertEquals(HttpStatusCode.Conflict, status)
        assertEquals("conversation_version_conflict", body.error.type)
        assertEquals("KAIT-E124", body.error.code)
        assertEquals(false, body.error.retryable)
    }

    @Test
    fun perCallTimeoutAndConfigurationCodesMapByOutcome() {
        val (timeoutStatus, timeoutBody) =
            kaitHttpError(KaitTimeoutException(1.seconds, perModelCall = true))
        assertEquals(HttpStatusCode.GatewayTimeout, timeoutStatus)
        assertEquals("timeout", timeoutBody.error.type)
        assertTrue("model call" in timeoutBody.error.message, timeoutBody.error.message)
        for (code in listOf("KAIT-E118", "KAIT-E119", "KAIT-E120")) {
            val (status, body) = kaitHttpError(KaitConfigurationException(code, "bad"))
            assertEquals(HttpStatusCode.InternalServerError, status, code)
            assertEquals("configuration_error", body.error.type, code)
            assertEquals(code, body.error.code)
        }
    }
}
