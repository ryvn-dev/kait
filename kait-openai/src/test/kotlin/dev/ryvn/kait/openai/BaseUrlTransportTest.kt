package dev.ryvn.kait.openai

import dev.ryvn.kait.KaitConfigurationException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An API key is never sent in cleartext: plain http is refused for any host but this machine. */
class BaseUrlTransportTest {
    private val key = "sk-test-base-url-0042"
    private val client = HttpClient(MockEngine { respondOk() })

    @Test
    fun `plain http to another host with a key is refused at construction with KAIT-E224`() {
        for (baseUrl in listOf("http://api.example.com/v1", "HTTP://gateway.internal:8080/v1", "http://10.0.0.7/v1")) {
            val refused = assertFailsWith<KaitConfigurationException>(baseUrl) {
                OpenAiChatModel(apiKey = key, model = "m", baseUrl = baseUrl, httpClient = client)
            }
            assertEquals("KAIT-E224", refused.code)
            assertFalse(key in refused.message.orEmpty(), refused.message)
            assertTrue("https" in refused.message.orEmpty(), refused.message)
        }
        assertFailsWith<KaitConfigurationException> { openAi(model = "m", apiKey = key, baseUrl = "http://api.example.com/v1", httpClient = client) }
    }

    @Test
    fun `plain http to this machine, https anywhere, and http without a key are accepted`() {
        val accepted = listOf(
            key to "http://localhost:11434/v1",
            key to "http://127.0.0.1:8080/v1",
            key to "http://127.4.5.6/v1",
            key to "http://[::1]:8080/v1",
            key to "https://api.example.com/v1",
            null to "http://ollama:11434/v1",
            " " to "http://ollama:11434/v1",
        )
        for ((apiKey, baseUrl) in accepted) {
            OpenAiChatModel(apiKey = apiKey, model = "m", baseUrl = baseUrl, httpClient = client)
        }
    }
}
