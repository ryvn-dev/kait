@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.awaitCancellation
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class CorrelationSku(val sku: String)

/** A failed request names the run it failed in once there is one, and a 429 or 503 says when to come back. */
class ErrorCorrelationTest {
    private fun failing(error: Throwable) = createAgent<Unit> {
        model = FakeModel.ofSteps(FakeStep.error(error))
        maxRetries = 0
        executionStore = InMemoryExecutionStore()
    }

    private fun ApplicationTestBuilder.app(routes: io.ktor.server.routing.Route.(io.ktor.server.application.Application) -> Unit) {
        application {
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { routes(this@application) }
        }
    }

    private suspend fun HttpClient.send(path: String, body: String = """{"message":"hi"}"""): HttpResponse = post(path) {
        header("X-User", "u1")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun errorOf(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject.getValue("error").jsonObject

    private fun sseErrorOf(body: String): JsonObject =
        errorOf(body.substringAfter("event: error\ndata: ").substringBefore("\n"))

    @Test
    fun `a turn that fails answers with the run id the request named`() = testApplication {
        app { kaitTurns(failing(ProviderException(500, "upstream")), context = { }) }

        val response = client.send("/turns/t1")

        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("t1", errorOf(response.bodyAsText())["runId"]?.jsonPrimitive?.content, response.bodyAsText())
    }

    @Test
    fun `a turn that does not exist answers 404 without a run id`() = testApplication {
        app { kaitTurns(failing(ProviderException(500, "upstream")), context = { }) }

        val response = client.send("/turns/none/resume", "")

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertFalse("runId" in errorOf(response.bodyAsText()), response.bodyAsText())
    }

    @Test
    fun `a run start that conflicts answers with the run id the request named`() = testApplication {
        app { application ->
            kaitRuns(RunRegistry(createAgent<Unit> { model = FakeModel { awaitCancellation() } }, application), context = { })
        }

        assertEquals(HttpStatusCode.Accepted, client.send("/runs/r1", """{"message":"first"}""").status)
        val conflict = client.send("/runs/r1", """{"message":"second"}""")

        assertEquals(HttpStatusCode.Conflict, conflict.status)
        assertEquals("r1", errorOf(conflict.bodyAsText())["runId"]?.jsonPrimitive?.content, conflict.bodyAsText())
    }

    @Test
    fun `a streamed failure after the run's first event carries that run's id`() = testApplication {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("sku", "A-1") }),
                FakeStep.error(ProviderException(500, "upstream")),
            )
            maxRetries = 0
            tools { readTool<CorrelationSku>("lookup", "Looks up a SKU") { "3 left" } }
        }
        app { kaitAgent(agent) }

        val body = client.send("/chat/stream").bodyAsText()

        val started = Json.parseToJsonElement(body.substringAfter("event: tool_started\ndata: ").substringBefore("\n")).jsonObject
        val runId = started.getValue("runId").jsonPrimitive.content
        assertTrue(runId.isNotEmpty(), body)
        assertEquals(runId, sseErrorOf(body)["runId"]?.jsonPrimitive?.content, body)
    }

    @Test
    fun `a streamed failure before any event and a failed chat POST carry no run id`() = testApplication {
        app { kaitAgent(failing(ProviderException(500, "upstream")), context = { }) }

        val streamed = client.send("/chat/stream").bodyAsText()
        val posted = client.send("/chat").bodyAsText()

        assertFalse("runId" in sseErrorOf(streamed), streamed)
        assertFalse("runId" in errorOf(posted), posted)
    }

    @Test
    fun `a rate limit answers 429 with the provider's delay in Retry-After, rounded up, and none when unknown`() = testApplication {
        app {
            kaitAgent(failing(RateLimitException(retryAfter = 1500.milliseconds)), context = { }, path = "/known")
            kaitAgent(failing(RateLimitException()), context = { }, path = "/unknown")
        }

        val known = client.send("/known")
        val unknown = client.send("/unknown")

        assertEquals(HttpStatusCode.TooManyRequests, known.status)
        assertEquals("2", known.headers[HttpHeaders.RetryAfter])
        assertEquals(HttpStatusCode.TooManyRequests, unknown.status)
        assertNull(unknown.headers[HttpHeaders.RetryAfter])
    }

    @Test
    fun `a registry at capacity answers 503 with Retry-After and no run id, since the run was not started`() = testApplication {
        app { application ->
            val agent = createAgent<Unit> { model = FakeModel { awaitCancellation() } }
            kaitRuns(RunRegistry(agent, application, maxRuns = 1), context = { })
        }

        assertEquals(HttpStatusCode.Accepted, client.send("/runs/r1").status)
        val refused = List(40) { client.send("/runs/r2") }
        val full = refused.first()

        assertTrue(refused.all { it.status == HttpStatusCode.ServiceUnavailable })
        val waits = refused.map { it.headers[HttpHeaders.RetryAfter]?.toInt() }.toSet()
        assertTrue(waits.all { it in 1..5 } && waits.size > 1, "refused clients come back spread over seconds; got $waits")
        assertFalse("runId" in errorOf(full.bodyAsText()), full.bodyAsText())
    }
}
