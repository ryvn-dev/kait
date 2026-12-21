package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** OpenAI's own endpoint needs a key, so a missing one is reported at construction; other servers may need none. */
class MissingApiKeyTest {
    private val requests = mutableListOf<HttpRequestData>()
    private val client = HttpClient(
        MockEngine { request ->
            requests += request
            respond(
                """{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    ) { expectSuccess = false }

    @Test
    fun `openAi without a key for the OpenAI endpoint throws KAIT-E225 naming OPENAI_API_KEY and apiKey`() {
        for (apiKey in listOf(null, "", "   ")) {
            val missing = assertFailsWith<KaitConfigurationException>("apiKey=$apiKey") {
                openAi(model = "gpt-6-luna", apiKey = apiKey, httpClient = client)
            }
            assertEquals("KAIT-E225", missing.code)
            val message = missing.message.orEmpty()
            assertTrue("OPENAI_API_KEY" in message, message)
            assertTrue("apiKey" in message, message)
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `the constructor and a default URL spelled differently refuse a missing key too`() {
        assertEquals(
            "KAIT-E225",
            assertFailsWith<KaitConfigurationException> { OpenAiChatModel(apiKey = null, model = "gpt-6-luna", httpClient = client) }.code,
        )
        for (baseUrl in listOf("https://api.openai.com/v1/", "https://API.OPENAI.COM/v1")) {
            assertEquals(
                "KAIT-E225",
                assertFailsWith<KaitConfigurationException>(baseUrl) {
                    openAi(model = "gpt-6-luna", baseUrl = baseUrl, httpClient = client)
                }.code,
            )
        }
    }

    @Test
    fun `a server that needs no key works without one and gets no Authorization header`() = runTest {
        for (baseUrl in listOf("http://localhost:11434/v1", "http://vllm:8000/v1", "https://gateway.example.com/v1")) {
            requests.clear()
            val model = openAi(model = "llama3", baseUrl = baseUrl, httpClient = client)
            val response = model.complete(ModelRequest(model = model, messages = listOf(Message.User("Hi"))))
            assertEquals("hi", response.message.text)
            assertNull(requests.single().headers[HttpHeaders.Authorization], baseUrl)
        }
    }

    @Test
    fun `a key for the OpenAI endpoint is accepted`() {
        openAi(model = "gpt-6-luna", apiKey = "sk-test-0042", httpClient = client)
    }
}
