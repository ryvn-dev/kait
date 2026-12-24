package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.manifestJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which server gets which key: one read by default goes to OpenAI's own host only, one the caller passes to any. */
class ApiKeyTest {
    private val secret = "sk-test-api-key-0042"
    private val sent = mutableListOf<String?>()
    private val client = HttpClient(
        MockEngine { request ->
            sent += request.headers[HttpHeaders.Authorization]
            respond(
                """{"choices":[{"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}]}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        },
    ) { expectSuccess = false }

    private suspend fun authorizationSent(apiKey: ApiKey?, baseUrl: String): String? {
        val model = openAi("m", apiKey, baseUrl = baseUrl, httpClient = client)
        model.complete(ModelRequest(model = model, messages = listOf(Message.User("Hi"))))
        return sent.removeAt(sent.lastIndex)
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `the agent manifest names the model and holds neither the key nor the server`() {
        val model = openAi("gpt-6-luna", ApiKey(secret), baseUrl = "https://gateway.example.com/v1", httpClient = client)
        assertEquals("gpt-6-luna", model.modelName)
        val manifest = createAgent(model) {}.manifestJson()
        assertTrue("\"name\": \"gpt-6-luna\"" in manifest, manifest)
        assertFalse(secret in manifest || "example.com" in manifest, manifest)
    }

    @Test
    fun `a key read by default goes to OpenAI's own host over https`() = runTest {
        val byDefault = defaultApiKey { name -> secret.takeIf { name == "OPENAI_API_KEY" } }
        for (baseUrl in listOf("https://api.openai.com/v1", "https://API.OPENAI.COM/v1/")) {
            assertEquals("Bearer $secret", authorizationSent(byDefault, baseUrl), baseUrl)
        }
    }

    @Test
    fun `a key read by default goes to no other server, a look-alike included`() = runTest {
        val byDefault = defaultApiKey { secret }
        val others = listOf(
            "http://localhost:11434/v1",
            "http://vllm:8000/v1",
            "https://gateway.example.com/v1",
            "https://api.openai.com.example.org/v1",
            "https://example-api.openai.com/v1",
            "https://api.openai.com@example.org/v1",
            "https://api.openai.com:443@example.org/v1",
            "https://example.org/api.openai.com/v1",
            "https://example.org/v1?host=api.openai.com",
        )
        for (baseUrl in others) assertNull(authorizationSent(byDefault, baseUrl), baseUrl)
    }

    @Test
    fun `a key read by default is no key for OpenAI's host over plain http`() {
        val refused = assertFailsWith<KaitConfigurationException> {
            openAi("m", defaultApiKey { secret }, baseUrl = "http://api.openai.com/v1", httpClient = client)
        }
        assertEquals("KAIT-E225", refused.code)
        assertFalse(secret in refused.message.orEmpty(), refused.message)
    }

    @Test
    fun `a key the caller passes goes to whatever server baseUrl names`() = runTest {
        for (baseUrl in listOf("https://api.openai.com/v1", "https://gateway.example.com/v1", "http://localhost:11434/v1")) {
            assertEquals("Bearer $secret", authorizationSent(ApiKey(secret), baseUrl), baseUrl)
        }
    }

    @Test
    fun `an unset or blank OPENAI_API_KEY is KAIT-E225 for OpenAI's host and no Authorization header elsewhere`() = runTest {
        for (value in listOf(null, "", "  ")) {
            val byDefault = defaultApiKey { value }
            assertNull(byDefault)
            assertEquals("KAIT-E225", assertFailsWith<KaitConfigurationException> { openAi("m", byDefault, httpClient = client) }.code)
            assertEquals("KAIT-E225", assertFailsWith<KaitConfigurationException> { OpenAiChatModel("m", byDefault, httpClient = client) }.code)
            assertNull(authorizationSent(byDefault, "https://gateway.example.com/v1"))
        }
    }

    @Test
    fun `fromEnv reads the variable it is given and is null when that one is unset`() {
        assertEquals(ApiKey(System.getenv("PATH")), ApiKey.fromEnv("PATH"))
        assertNull(ApiKey.fromEnv("KAIT_TEST_VARIABLE_NOBODY_SETS"))
    }

    @Test
    fun `a blank key is refused with KAIT-E225`() {
        for (blank in listOf("", "   ")) {
            val refused = assertFailsWith<KaitConfigurationException> { ApiKey(blank) }
            assertEquals("KAIT-E225", refused.code)
            assertTrue("OPENAI_API_KEY" in refused.message.orEmpty(), refused.message)
        }
    }

    @Test
    fun `a key never prints itself and is equal by value`() {
        assertFalse(secret in ApiKey(secret).toString())
        assertEquals(ApiKey(secret), ApiKey(secret))
        assertEquals(ApiKey(secret).hashCode(), ApiKey(secret).hashCode())
        assertNotEquals(ApiKey(secret), ApiKey("another"))
    }
}
