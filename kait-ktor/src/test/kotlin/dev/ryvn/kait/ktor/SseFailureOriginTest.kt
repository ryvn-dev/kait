@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLog
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import java.io.IOException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class Article(val title: String)

private class ResponseClosed : RuntimeException("the response is closed")

/** A failure of the run ends the stream with an `error` event; only a failure of the write itself is the client leaving. */
class SseFailureOriginTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun faults(): List<CapturedLog> = CapturedLogs.from("dev.ryvn.kait").filter { it.level == Level.ERROR }

    private fun errorOf(body: String): JsonObject {
        assertTrue("event: error\ndata: " in body, body)
        val data = body.substringAfter("event: error\ndata: ").substringBefore("\n")
        return Json.parseToJsonElement(data).jsonObject.getValue("error").jsonObject
    }

    private fun assertFaultAfterWrite(body: String) {
        val error = errorOf(body)
        assertEquals("internal_error", error.getValue("type").jsonPrimitive.content)
        assertFalse(error.getValue("retryable").jsonPrimitive.boolean, error.toString())
        assertTrue("A write tool already ran" in error.getValue("message").jsonPrimitive.content, error.toString())
        assertFalse("db-internal-7" in body, body)
        val logged = faults().single().throwable
        assertTrue(logged is IOException, CapturedLogs.all().toString())
        assertEquals("db-internal-7 reset the connection", logged.message)
    }

    private fun publisher(): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("publish", buildJsonObject { put("title", "p1") }),
            FakeStep.error(IOException("db-internal-7 reset the connection")),
        )
        maxRetries = 0
        executionStore = InMemoryExecutionStore()
        tools {
            writeTool<Article>(
                "publish", "Publish an article",
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
            ) { input, _, _ -> "published ${input.title}" }
        }
    }

    private suspend fun writeTurnSse(flow: Flow<AgentEvent>, write: suspend (String) -> Unit) = writeSseOf(
        flow,
        heartbeatInterval = null,
        errorOf = { error, afterWrite -> turnHttpError(error, afterWrite) },
        runIdOf = { null },
        render = { it.toSse(exposeToolPayloads = false, eventIds = false) },
        write = write,
        runId = "trip-1",
    )

    @Test
    fun `a flow that throws an IOException ends with an error event and is logged`() = runTest {
        val writers = listOf<suspend (Flow<AgentEvent>, suspend (String) -> Unit) -> Unit>(
            { flow, write -> writeAgentSse(flow, heartbeatInterval = null, write = write) },
            ::writeTurnSse,
        )
        for (writer in writers) {
            CapturedLogs.clear()
            val chunks = mutableListOf<String>()
            writer(
                flow {
                    emit(AgentEvent.Token("hi"))
                    throw IOException("db-internal-7 reset the connection")
                },
            ) { chunks += it }

            assertEquals("internal_error", errorOf(chunks.last()).getValue("type").jsonPrimitive.content)
            assertFalse(chunks.any { "db-internal-7" in it }, chunks.toString())
            assertEquals("db-internal-7 reset the connection", faults().single().throwable?.message)
        }
    }

    @Test
    fun `a write that throws propagates whatever its type, and no event is written after it`() = runTest {
        for (gone in listOf(ResponseClosed(), IOException("broken pipe"))) {
            val writers = listOf<suspend (Flow<AgentEvent>, suspend (String) -> Unit) -> Unit>(
                { flow, write -> writeAgentSse(flow, heartbeatInterval = null, write = write) },
                ::writeTurnSse,
            )
            for (writer in writers) {
                val chunks = mutableListOf<String>()
                val thrown = assertFailsWith<Exception> {
                    writer(flowOf(AgentEvent.Token("hi"))) { chunk ->
                        chunks += chunk
                        if ("event:" in chunk) throw gone
                    }
                }

                assertEquals(gone::class, thrown::class)
                assertEquals(1, chunks.count { "event:" in it }, chunks.toString())
                assertEquals(emptyList(), faults())
            }
        }
    }

    @Test
    fun `an IOException of the run after a write is a logged error event that is not retryable on the chat route`() = testApplication {
        application {
            install(Kait) {
                agent = publisher()
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitAgent("/chat") }
        }

        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"publish it"}""")
        }

        assertFaultAfterWrite(response.bodyAsText())
    }

    @Test
    fun `an IOException of the run after a write is a logged error event that is not retryable on the turn routes`() = testApplication {
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitTurns(publisher(), context = { }) }
        }

        val response = client.post("/turns/trip-1/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"publish it"}""")
        }

        val body = response.bodyAsText()
        assertFaultAfterWrite(body)
        assertEquals("trip-1", errorOf(body)["runId"]?.jsonPrimitive?.content, body)
    }
}
