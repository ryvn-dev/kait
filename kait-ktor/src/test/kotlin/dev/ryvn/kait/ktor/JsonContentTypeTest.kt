@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class JsonContentTypeTest {
    private val model = FakeModel.scripted("ok", "ok", "ok", "ok")

    private val postRoutes = listOf(
        "/chat", "/chat/stream", "/runs/r1", "/turns/t1", "/turns/t1/stream", "/turns/t1/decisions",
        "/turns/t1/resume", "/turns/t1/resume/stream", "/approvals/AAAAAAAAAAAAAAAAAAAAAA/decisions",
    )

    private fun ApplicationTestBuilder.app() {
        application {
            val registry = RunRegistry(createAgent<Unit> { this.model = this@JsonContentTypeTest.model }, this)
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing {
                kaitAgent(createAgent { this.model = this@JsonContentTypeTest.model }, "/chat")
                kaitRuns(registry, context = { })
                kaitTurns(
                    createAgent<Unit> {
                        this.model = this@JsonContentTypeTest.model
                        executionStore = InMemoryExecutionStore()
                    },
                    context = { },
                )
            }
        }
    }

    private suspend fun assertUnsupported(response: HttpResponse, path: String) {
        assertEquals(HttpStatusCode.UnsupportedMediaType, response.status, path)
        val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("error").jsonObject
        assertEquals("unsupported_media_type", error.getValue("type").jsonPrimitive.content, path)
    }

    @Test
    fun `every POST route answers 415 to a form, a text body or no content type, and nothing runs`() = testApplication {
        app()

        for (path in postRoutes) {
            val form = client.post(path) {
                header("X-User", "alice")
                setBody(TextContent("message=hi", ContentType.Application.FormUrlEncoded))
            }
            assertUnsupported(form, path)
            val text = client.post(path) {
                header("X-User", "alice")
                setBody(TextContent("""{"message":"hi"}""", ContentType.Text.Plain))
            }
            assertUnsupported(text, path)
            val none = client.post(path) { header("X-User", "alice") }
            assertUnsupported(none, path)
        }
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `JSON with a charset parameter is accepted`() = testApplication {
        app()

        val response = client.post("/chat") {
            header("X-User", "alice")
            setBody(TextContent("""{"message":"hi"}""", ContentType.Application.Json.withParameter("charset", "utf-8")))
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `a resume with the JSON content type and no body is not refused for its content type`() = testApplication {
        app()

        val response = client.post("/turns/t1/resume") {
            header("X-User", "alice")
            contentType(ContentType.Application.Json)
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
    }
}
