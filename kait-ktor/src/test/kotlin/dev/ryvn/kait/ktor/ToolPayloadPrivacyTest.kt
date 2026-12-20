package dev.ryvn.kait.ktor

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
data class PrivacyInput(val secret: String)

class ToolPayloadPrivacyTest {
    private fun agent() = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("secret", "arg-secret") }),
            FakeStep.Reply("done"),
        )
        maxRetries = 0
        tools {
            readTool<PrivacyInput>("lookup", "Lookup") { _, _ -> "result-secret" }
        }
    }

    @Test
    fun sseHidesToolPayloadsByDefault() = testApplication {
        application {
            install(Kait) {
                agent = agent()
                principalId = { "alice" }
                heartbeatInterval = null
            }
            routing { kaitAgent("/chat") }
        }
        val body = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Hi"}""")
        }.bodyAsText()
        assertTrue(body.contains("\"name\":\"lookup\""), body)
        assertTrue(body.contains("\"outcome\":\"Completed\""), body)
        assertFalse(body.contains("arg-secret"), body)
        assertFalse(body.contains("result-secret"), body)
        assertTrue(body.contains("\"arguments\":null"), body)
        assertTrue(body.contains("\"result\":null"), body)
    }

    @Test
    fun sseExposesToolPayloadsWhenOptedIn() = testApplication {
        application {
            install(Kait) {
                agent = agent()
                principalId = { "alice" }
                heartbeatInterval = null
                exposeToolPayloads = true
            }
            routing { kaitAgent("/chat") }
        }
        val body = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Hi"}""")
        }.bodyAsText()
        assertTrue(body.contains("arg-secret"), body)
        assertTrue(body.contains("result-secret"), body)
    }
}
