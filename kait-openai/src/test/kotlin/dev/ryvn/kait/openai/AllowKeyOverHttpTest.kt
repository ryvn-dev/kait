package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `allowKeyOverHttp = true` is the explicit opt-in for sending a key over plain http to another host. */
@OptIn(ExperimentalKaitApi::class)
class AllowKeyOverHttpTest {
    private val key = "sk-test-cleartext-0042"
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
    fun `KAIT-E224 names allowKeyOverHttp as the opt-in`() {
        val refused = assertFailsWith<KaitConfigurationException> {
            openAi(model = "m", apiKey = ApiKey(key), baseUrl = "http://gateway.internal:8080/v1", httpClient = client)
        }
        assertEquals("KAIT-E224", refused.code)
        val message = refused.message.orEmpty()
        assertTrue("allowKeyOverHttp = true" in message, message)
        assertFalse(key in message, message)
    }

    @Test
    fun `with allowKeyOverHttp the key goes over plain http to another host`() = runTest {
        val model = openAi(
            model = "m",
            apiKey = ApiKey(key),
            baseUrl = "http://gateway.internal:8080/v1",
            httpClient = client,
            allowKeyOverHttp = true,
        )
        model.complete(ModelRequest(model = model, messages = listOf(Message.User("Hi"))))
        val sent = requests.single()
        assertEquals("http", sent.url.protocol.name)
        assertEquals("Bearer $key", sent.headers[HttpHeaders.Authorization])
    }

    @Test
    fun `allowKeyOverHttp false still refuses and https or this machine need no opt-in`() {
        assertEquals(
            "KAIT-E224",
            assertFailsWith<KaitConfigurationException> {
                openAi(model = "m", apiKey = ApiKey(key), baseUrl = "http://10.0.0.7/v1", httpClient = client, allowKeyOverHttp = false)
            }.code,
        )
        openAi(model = "m", apiKey = ApiKey(key), baseUrl = "https://gateway.example.com/v1", httpClient = client)
        openAi(model = "m", apiKey = ApiKey(key), baseUrl = "http://localhost:11434/v1", httpClient = client)
    }
}
