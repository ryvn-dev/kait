package dev.ryvn.kait.ktor

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ErrorStatusMappingTest {
    @Test
    fun `tool denial maps by code to 403 with KAIT code`() {
        val (status, body) = ToolDeniedException("purchase.create", "no").toHttpError()
        assertEquals(HttpStatusCode.Forbidden, status)
        assertEquals("tool_denied", body.error.type)
        assertEquals("KAIT-E114", body.error.code)
    }

    @Test
    fun `configuration error maps by code band with KAIT code`() {
        val error = KaitConfigurationException("KAIT-E207", "bad root")
        val (status, body) = error.toHttpError()
        assertEquals(HttpStatusCode.InternalServerError, status)
        assertEquals("configuration_error", body.error.type)
        assertEquals("KAIT-E207", body.error.code)
        assertTrue(!body.error.message.contains("bad root"))
    }

    @Test
    fun `a denied call goes back to the model and the route answers 200`() =
        deniedCall(throwing = false) { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue("I may not do that." in response.bodyAsText())
        }

    @Test
    fun `a denied call answers 403 when the agent throws on tool errors`() =
        deniedCall(throwing = true) { response ->
            assertEquals(HttpStatusCode.Forbidden, response.status)
            val body = response.bodyAsText()
            assertTrue("\"tool_denied\"" in body && "\"KAIT-E114\"" in body, body)
        }

    @Serializable
    private class NoInput

    private fun deniedCall(throwing: Boolean, check: suspend (HttpResponse) -> Unit) = testApplication {
        install(Kait) {
            agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall("delete"), FakeStep.reply("I may not do that."))
                throwOnToolError = throwing
                tools {
                    writeTool<NoInput>(
                        "delete", "Delete everything",
                        allow = { _, _ -> ToolDecision.Deny("not yours") },
                        idempotencyKey = { _, _ -> "delete" },
                    ) { _, _, _ -> "deleted" }
                }
            }
            allowAnonymous = true
        }
        routing { kaitAgent("/chat") }
        check(
            client.post("/chat") {
                contentType(ContentType.Application.Json)
                setBody("""{"message": "Delete it"}""")
            },
        )
    }
}
