package dev.ryvn.kait.examples.chat

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KtorChatTest {

    private suspend fun ApplicationTestBuilder.chat(
        user: String,
        password: String,
        message: String,
    ): HttpResponse = client.post("/chat") {
        contentType(ContentType.Application.Json)
        basicAuth(user, password)
        setBody("""{"message":"$message","conversationId":"trip"}""")
    }

    @Test
    fun `chat calls the weather tool and answers`() = testApplication {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("It is sunny in Taipei."),
        )
        application { chatModule(weatherAgent(model)) }

        val response = chat("alice", "wonderland", "Weather in Taipei?")

        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains(""""text":"It is sunny in Taipei.""""))
        val toolResult = model.requests[1].messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals("Sunny, 24 C in Taipei", toolResult.text)
    }

    @Test
    fun `each user has their own history for the same conversation id`() = testApplication {
        val echoHistory = FakeModel { request ->
            val said = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
            ModelResponse(Message.Assistant(said))
        }
        application { chatModule(weatherAgent(echoHistory)) }

        chat("alice", "wonderland", "alice-secret")
        val bob = chat("bob", "builder", "bob-hello").bodyAsText()
        val alice = chat("alice", "wonderland", "alice-again").bodyAsText()

        assertFalse(bob.contains("alice-secret"), bob)
        assertTrue(alice.contains("alice-secret|alice-again"), alice)
    }

    @Test
    fun `wrong password is rejected before the agent runs`() = testApplication {
        val model = FakeModel.scripted("never sent")
        application { chatModule(weatherAgent(model)) }

        val response = chat("alice", "guess", "Hi")

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertTrue(model.requests.isEmpty())
    }
}
