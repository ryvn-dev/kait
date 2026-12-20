@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private class ListenerProbeInput(val city: String)

class PostResponseRunIdListenerTest {

    private fun responseRunId(body: String): String =
        Json.parseToJsonElement(body).jsonObject.getValue("runId").jsonPrimitive.content

    @Test
    fun `the POST response runId is the run id the listener saw for the model and tool calls`() = testApplication {
        val modelRunIds = mutableListOf<String>()
        val toolRunIds = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("weather", buildJsonObject { put("city", "Taipei") }),
                FakeStep.reply("Sunny in Taipei."),
            )
            maxRetries = 0
            tools {
                readTool<ListenerProbeInput>("weather", "Weather for a city") { _, _ -> "sunny" }
            }
            middleware {
                wrapModelCall { request, handler ->
                    modelRunIds += currentCoroutineContext()[KaitRun]!!.runId
                    handler(request)
                }
                wrapToolCall { request, handler ->
                    toolRunIds += request.runId
                    handler(request)
                }
            }
        }
        application {
            install(Kait) {
                this.agent = agent
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitAgent("/chat") }
        }

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Weather in Taipei?"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val runId = responseRunId(response.bodyAsText())
        assertTrue(runId.isNotBlank())
        assertEquals(listOf(runId, runId), modelRunIds)
        assertEquals(listOf(runId), toolRunIds)
    }

    @Test
    fun `each POST response carries its own run id matching what the listener saw for that run`() = testApplication {
        val seen = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted("first answer", "second answer")
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    seen += currentCoroutineContext()[KaitRun]!!.runId
                    handler(request)
                }
            }
        }
        application {
            install(Kait) {
                this.agent = agent
                principalId = { call -> call.request.headers["X-User"] }
                heartbeatInterval = null
            }
            routing { kaitAgent("/chat") }
        }

        val runIds = mutableListOf<String>()
        repeat(2) {
            val response = client.post("/chat") {
                contentType(ContentType.Application.Json)
                header("X-User", "alice")
                setBody("""{"message":"Hi"}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            runIds += responseRunId(response.bodyAsText())
        }
        assertEquals(seen, runIds)
        assertTrue(runIds[0] != runIds[1], runIds.toString())
        assertTrue(runIds.all { it.isNotBlank() }, runIds.toString())
    }
}
