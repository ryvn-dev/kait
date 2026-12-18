package dev.ryvn.kait.ktor

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.ToolCallOutcome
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
}
