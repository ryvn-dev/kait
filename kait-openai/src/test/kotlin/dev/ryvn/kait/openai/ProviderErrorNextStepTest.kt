package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** A refused call says what to do next, from the status and the provider's retry answer, never from more of the body. */
class ProviderErrorNextStepTest {
    private val root = "https://models.example.test/v1"
    private val laterStep = "Send the request again later; a turn from start keeps its state, so resume it."
    private val retried = "A Kait agent retries this status up to maxRetries times before it throws, with each earlier " +
        "attempt as a suppressed exception; a direct model call is not retried."
    private val requestStep = "The provider refused the request as it was sent. Unless its text above names the cause, check " +
        "in this order: the model name, a parameter that this model or endpoint does not accept (reasoningEffort, " +
        "extraBody), a conversation longer than the model's context window, and the schemas of the tools and of the " +
        "output type."

    private fun model(
        status: Int,
        body: String,
        api: OpenAiApi = OpenAiApi.ChatCompletions,
        shouldRetry: String? = null,
        calls: () -> Unit = {},
    ) = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "m",
        baseUrl = root,
        api = api,
        httpClient = HttpClient(
            MockEngine {
                calls()
                val headers = listOfNotNull(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.RetryAfter to listOf("0"),
                    shouldRetry?.let { "x-should-retry" to listOf(it) },
                )
                respond(body, HttpStatusCode.fromValue(status), headersOf(*headers.toTypedArray()))
            },
        ) { expectSuccess = false },
    )

    private fun request(model: OpenAiChatModel) = ModelRequest(model, listOf(Message.User("hi")))

    private suspend fun assertRefused(expected: String, model: OpenAiChatModel) {
        assertEquals(expected, assertFailsWith<ProviderException> { model.complete(request(model)) }.message)
        assertEquals(expected, assertFailsWith<ProviderException> { model.stream(request(model)).toList() }.message)
    }

    private fun error(text: String) = """{"error":{"message":"$text"}}"""

    @Test
    fun `a 400 names what to check in the request, in order`() = runTest {
        assertRefused(
            "KAIT-E301: Provider error (HTTP 400) from $root/chat/completions: Unknown parameter. $requestStep",
            model(400, error("Unknown parameter.")),
        )
    }

    @Test
    fun `a body that is not quoted stays out of the message and the next step is still there`() = runTest {
        val body = "<html>hello-secret</html>"
        assertRefused(
            "KAIT-E301: Provider error (HTTP 400) from $root/chat/completions: body length ${body.length} chars. $requestStep",
            model(400, body),
        )
    }

    @Test
    fun `a 400 for another reason is not sent again without the native response schema`() = runTest {
        var calls = 0
        val model = model(400, error("Unknown parameter.")) { calls++ }
        val request = request(model).withResponseSchema(buildJsonObject { put("type", "object") }, "Label")
        assertFailsWith<ProviderException> { model.complete(request) }
        assertEquals(1, calls)
    }

    @Test
    fun `a 404 names the path, the model name and the other API`() = runTest {
        val expected = mapOf(
            OpenAiApi.ChatCompletions to ("/chat/completions" to "Responses"),
            OpenAiApi.Responses to ("/responses" to "ChatCompletions"),
        )
        for ((api, names) in expected) {
            val (path, other) = names
            assertRefused(
                "KAIT-E301: Provider error (HTTP 404) from $root$path: Not Found. The provider has no such endpoint or no such " +
                    "model, and the status alone does not say which. Check that baseUrl is the API root, to which Kait adds " +
                    "$path, then the model name (on some hosts a deployment name), and whether the model or host needs " +
                    "api = OpenAiApi.$other.",
                model(404, error("Not Found"), api),
            )
        }
    }

    @Test
    fun `a 5xx says the provider failed, who retried it and to go on later`() = runTest {
        for (status in listOf(500, 502, 503, 529)) {
            assertRefused(
                "KAIT-E301: Provider error (HTTP $status) from $root/chat/completions: busy. The provider failed to handle the " +
                    "request. $retried $laterStep",
                model(status, error("busy")),
            )
        }
    }

    @Test
    fun `a 408 or 409 says who retried it and to go on later`() = runTest {
        for (status in listOf(408, 409)) {
            assertRefused(
                "KAIT-E301: Provider error (HTTP $status) from $root/chat/completions: busy. $retried $laterStep",
                model(status, error("busy")),
            )
        }
    }

    @Test
    fun `a failure the provider says not to retry does not claim a retry`() = runTest {
        assertRefused(
            "KAIT-E301: Provider error (HTTP 503) from $root/chat/completions: busy. The provider failed to handle the request. " +
                "The provider said not to retry this now, so a Kait agent does not. $laterStep",
            model(503, error("busy"), shouldRetry = "false"),
        )
        assertRefused(
            "KAIT-E301: Provider error (HTTP 409) from $root/chat/completions: busy. The provider said not to retry this now, " +
                "so a Kait agent does not. $laterStep",
            model(409, error("busy"), shouldRetry = "false"),
        )
        assertRefused(
            "KAIT-E301: Provider error (HTTP 429) from $root/chat/completions: slow down. The provider said not to retry this " +
                "rate limit: send fewer requests, or raise the limit with the provider.",
            model(429, error("slow down"), shouldRetry = "false"),
        )
    }

    @Test
    fun `what a 5xx says of an agent's retries is what the agent does`() = runBlocking {
        for ((answer, attempts) in listOf(null to 3, "false" to 1)) {
            var calls = 0
            val chat = model(503, error("busy"), shouldRetry = answer) { calls++ }
            val failure = assertFailsWith<ProviderException> { createAgent { model = chat; maxRetries = 2 }.invoke("hi") }
            assertEquals(attempts, calls, "$answer")
            assertEquals(attempts - 1, failure.suppressed.size, "$answer")
            assertEquals(answer == null, retried in failure.message!!, failure.message)
        }
        var direct = 0
        val chat = model(503, error("busy")) { direct++ }
        assertFailsWith<ProviderException> { chat.complete(request(chat)) }
        assertEquals(1, direct)
    }

    @Test
    fun `the next step comes from the status, not from what the body says`() = runTest {
        val model = model(400, """{"error":{"message":"Bad value","param":"param-secret","code":"code-secret"},"prompt":"prompt-secret"}""")
        val message = assertFailsWith<ProviderException> { model.complete(request(model)) }.message!!
        for (secret in listOf("param-secret", "code-secret", "prompt-secret")) assertFalse(secret in message, message)
    }
}
