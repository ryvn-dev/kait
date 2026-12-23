package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ProviderRetryLoggingTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    @Test
    fun `the retry without the native response schema is logged at DEBUG without the request, key or reply`() = runTest {
        var calls = 0
        val engine = MockEngine {
            calls++
            if (calls == 1) {
                respond(
                    """{"error":{"message":"response_format json_schema is not supported"}}""",
                    HttpStatusCode.BadRequest,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond(
                    """{"choices":[{"message":{"content":"{\"label\":\"reply-secret\"}"},"finish_reason":"stop"}]}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("sk-key-secret"),
            model = "gpt-6-luna",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val request = ModelRequest(model = model, messages = listOf(Message.User("question-secret")))
            .withResponseSchema(buildJsonObject { put("type", "object") }, "Label")

        model.complete(request)

        val lines = CapturedLogs.from("dev.ryvn.kait")
        assertEquals(listOf(Level.DEBUG), lines.map { it.level }, lines.toString())
        assertEquals(400, lines.single().keyValues["status"])
        for (secret in listOf("sk-key-secret", "question-secret", "reply-secret")) {
            assertFalse(secret in lines.single().message + lines.single().keyValues, lines.toString())
        }
    }
}
