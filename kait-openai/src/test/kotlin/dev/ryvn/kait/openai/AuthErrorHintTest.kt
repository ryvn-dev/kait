package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A rejected key (HTTP 401 or 403) names where the key comes from, never the key itself. */
class AuthErrorHintTest {
    private val key = "sk-test-auth-hint-0042"

    private fun model(status: HttpStatusCode, body: String, apiKey: String? = key, baseUrl: String = "https://api.openai.com/v1") =
        openAi(
            model = "gpt-6-luna",
            apiKey = apiKey?.let(::ApiKey),
            baseUrl = baseUrl,
            httpClient = HttpClient(
                MockEngine { respond(body, status, headersOf(HttpHeaders.ContentType, "application/json")) },
            ) { expectSuccess = false },
        )

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("Hi")))

    @Test
    fun `a 401 or 403 names OPENAI_API_KEY and the apiKey passed without printing the key`() = runTest {
        for (status in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)) {
            val model = model(status, """{"error":{"message":"Incorrect API key provided: $key."}}""")
            val error = assertFailsWith<ProviderException>(status.toString()) { model.complete(request(model)) }
            val message = error.message.orEmpty()
            assertEquals(status.value, error.statusCode)
            assertTrue("OPENAI_API_KEY" in message && "apiKey" in message, message)
            assertFalse(key in message, message)
        }
    }

    @Test
    fun `a streamed 401 carries the same hint`() = runTest {
        val model = model(HttpStatusCode.Unauthorized, """{"error":{"message":"invalid key"}}""")
        val error = assertFailsWith<ProviderException> { model.stream(request(model)).toList() }
        assertTrue("OPENAI_API_KEY" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `a 401 from a server called without a key says no apiKey was passed`() = runTest {
        val model = model(HttpStatusCode.Unauthorized, """{"error":"unauthorized"}""", apiKey = null, baseUrl = "https://gateway.example.com/v1")
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        val message = error.message.orEmpty()
        assertTrue("no apiKey was passed" in message, message)
        assertTrue("OPENAI_API_KEY" in message, message)
    }

    @Test
    fun `a missing scope keeps its own hint`() = runTest {
        val model = model(HttpStatusCode.Unauthorized, """{"error":{"message":"Missing scopes: model.request"}}""")
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        val message = error.message.orEmpty()
        assertTrue("switch the OpenAI API mode" in message, message)
        assertFalse("OPENAI_API_KEY" in message, message)
    }
}
