package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.UnknownContentPart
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
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKaitApi::class)
class ProviderFailureKindsTest {

    private fun model(engine: MockEngine): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "gpt-6-luna",
        httpClient = HttpClient(engine) { expectSuccess = false },
    )

    private fun request(model: OpenAiChatModel): ModelRequest = ModelRequest(
        model = model,
        messages = listOf(Message.User("hi")),
    )

    private fun failing(status: HttpStatusCode, body: String = "{}"): MockEngine =
        MockEngine {
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }

    @Test
    fun `unsendable content part fails with KAIT-E212 before any HTTP call`() = runTest {
        var httpCalls = 0
        val engine = MockEngine {
            httpCalls++
            respond("{}", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val chatModel = model(engine)
        val error = assertFailsWith<KaitConfigurationException> {
            chatModel.complete(
                ModelRequest(
                    model = chatModel,
                    messages = listOf(
                        Message.User(
                            "look",
                            parts = listOf(
                                UnknownContentPart("image", buildJsonObject { put("url", "x") }),
                            ),
                        ),
                    ),
                ),
            )
        }
        assertEquals("KAIT-E212", error.code)
        assertEquals(0, httpCalls)
    }

    @Test
    fun `unsendable content part on a stream also fails with KAIT-E212`() = runTest {
        val chatModel = model(failing(HttpStatusCode.OK))
        val error = assertFailsWith<KaitConfigurationException> {
            chatModel.stream(
                ModelRequest(
                    model = chatModel,
                    messages = listOf(
                        Message.User(
                            "look",
                            parts = listOf(
                                UnknownContentPart("audio", buildJsonObject { put("id", "1") }),
                            ),
                        ),
                    ),
                ),
            ).toList()
        }
        assertEquals("KAIT-E212", error.code)
    }

    @Test
    fun `http 429 is a rate limit error with KAIT-E302`() = runTest {
        val chatModel = model(failing(HttpStatusCode.TooManyRequests))
        val error = assertFailsWith<RateLimitException> { chatModel.complete(request(chatModel)) }
        assertEquals("KAIT-E302", error.code)
    }

    @Test
    fun `http 429 without a readable Retry-After has an unknown retry delay`() = runTest {
        val chatModel = model(failing(HttpStatusCode.TooManyRequests))
        val error = assertFailsWith<RateLimitException> { chatModel.complete(request(chatModel)) }
        assertNull(error.retryAfter)
        assertNull(parseRetryAfter(null))
        assertNull(parseRetryAfter("soon"))
        assertEquals(3.seconds, parseRetryAfter("3"))
    }

    @Test
    fun `http 500 is a provider error with KAIT-E301`() = runTest {
        val chatModel = model(failing(HttpStatusCode.InternalServerError))
        val error = assertFailsWith<ProviderException> { chatModel.complete(request(chatModel)) }
        assertEquals("KAIT-E301", error.code)
        assertEquals(500, error.statusCode)
    }

    @Test
    fun `http 400 is a provider error and not a rate limit`() = runTest {
        val chatModel = model(failing(HttpStatusCode.BadRequest))
        val error = assertFailsWith<ProviderException> { chatModel.complete(request(chatModel)) }
        assertEquals(400, error.statusCode)
    }

    @Test
    fun `malformed success body is a provider error not a parse crash`() = runTest {
        val chatModel = model(failing(HttpStatusCode.OK, body = "not json"))
        assertFailsWith<ProviderException> { chatModel.complete(request(chatModel)) }
    }

    @Test
    fun `empty stream body fails instead of completing silently`() = runTest {
        val engine = MockEngine {
            respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
        val chatModel = model(engine)
        val error = runCatching { chatModel.stream(request(chatModel)).toList() }
        assertTrue(error.isFailure, "empty stream must not succeed: ${error.getOrNull()}")
    }

    private fun stream(body: String): MockEngine =
        MockEngine {
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }

    @Test
    fun `a string error code in a 200 body is not read as a status and is not retryable`() = runTest {
        for (body in listOf(
            """{"error":{"message":"Incorrect API key","type":"invalid_request_error","code":"invalid_api_key"}}""",
            """{"error":{"message":"Too long","type":"invalid_request_error","code":"context_length_exceeded"}}""",
            """{"error":{"message":"Bad field","type":"invalid_request_error","code":null}}""",
        )) {
            val chatModel = model(failing(HttpStatusCode.OK, body = body))
            val error = assertFailsWith<ProviderException>(body) { chatModel.complete(request(chatModel)) }
            assertEquals(200, error.statusCode, body)
        }
    }

    @Test
    fun `a transient string error code in a 200 body stays retryable with no status`() = runTest {
        val chatModel = model(failing(HttpStatusCode.OK, body = """{"error":{"message":"busy","code":"server_error"}}"""))
        val error = assertFailsWith<ProviderException> { chatModel.complete(request(chatModel)) }
        assertNull(error.statusCode)
    }

    @Test
    fun `a rate limit sent in a 200 body or inside a stream is a rate limit error`() = runTest {
        val body = """{"error":{"message":"Slow down","type":"requests","code":"rate_limit_exceeded"}}"""
        val chatModel = model(failing(HttpStatusCode.OK, body = body))
        assertEquals("KAIT-E302", assertFailsWith<RateLimitException> { chatModel.complete(request(chatModel)) }.code)

        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":null}]}\n\n" +
            "data: {\"error\":{\"message\":\"Slow down\",\"code\":\"rate_limit_exceeded\"}}\n\n"
        val streaming = model(stream(sse))
        assertFailsWith<RateLimitException> { streaming.stream(request(streaming)).toList() }

        val numeric = model(stream("data: {\"error\":{\"message\":\"Slow down\",\"code\":429}}\n\n"))
        assertFailsWith<RateLimitException> { numeric.stream(request(numeric)).toList() }

        val responses = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "gpt-6-luna",
            api = OpenAiApi.Responses,
            httpClient = HttpClient(
                stream("data: {\"type\":\"error\",\"code\":\"rate_limit_exceeded\",\"message\":\"Slow down\"}\n\n"),
            ) { expectSuccess = false },
        )
        assertFailsWith<RateLimitException> { responses.stream(request(responses)).toList() }
    }

    private val quotaBody = """{"error":{"message":"You exceeded your current quota, please check your plan and """ +
        """billing details.","type":"insufficient_quota","param":null,"code":"insufficient_quota"}}"""

    private fun model(api: OpenAiApi, engine: MockEngine): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "gpt-6-luna",
        api = api,
        httpClient = HttpClient(engine) { expectSuccess = false },
    )

    @Test
    fun `an HTTP 429 for an exhausted quota is a permanent provider error in both APIs, streamed or not`() = runTest {
        for (api in OpenAiApi.entries) {
            val chatModel = model(api, failing(HttpStatusCode.TooManyRequests, body = quotaBody))
            val completed = assertFailsWith<ProviderException>("$api complete") { chatModel.complete(request(chatModel)) }
            val streamed = assertFailsWith<ProviderException>("$api stream") {
                chatModel.stream(request(chatModel)).toList()
            }
            for (error in listOf(completed, streamed)) {
                assertEquals(429, error.statusCode, "$api")
                assertEquals("KAIT-E301", error.code, "$api")
                assertTrue("quota" in error.message!!, error.message)
            }
        }
    }

    @Test
    fun `a quota provider error in a 200 body or stream is permanent, also with a numeric 429 code`() = runTest {
        val inBody = model(failing(HttpStatusCode.OK, body = quotaBody))
        assertEquals(200, assertFailsWith<ProviderException> { inBody.complete(request(inBody)) }.statusCode)

        val numeric = model(
            stream("data: {\"error\":{\"message\":\"Out of quota\",\"type\":\"insufficient_quota\",\"code\":429}}\n\n"),
        )
        assertEquals(429, assertFailsWith<ProviderException> { numeric.stream(request(numeric)).toList() }.statusCode)

        val responses = model(
            OpenAiApi.Responses,
            stream("data: {\"type\":\"error\",\"code\":\"insufficient_quota\",\"message\":\"Out of quota\"}\n\n"),
        )
        assertEquals(200, assertFailsWith<ProviderException> { responses.stream(request(responses)).toList() }.statusCode)
    }

    @Test
    fun `an agent does not retry an exhausted quota in either API and still retries a rate limit`() = runBlocking {
        for (api in OpenAiApi.entries) {
            var quotaCalls = 0
            val quota = MockEngine {
                quotaCalls++
                respond(quotaBody, HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            val quotaAgent = createAgent { model = model(api, quota) }
            assertEquals(429, assertFailsWith<ProviderException>("$api") { quotaAgent.invoke("hi") }.statusCode)
            assertEquals(1, quotaCalls, "$api quota requests")
        }

        var rateCalls = 0
        val rate = MockEngine {
            rateCalls++
            respond(
                """{"error":{"message":"Rate limit reached","type":"requests","code":"rate_limit_exceeded"}}""",
                HttpStatusCode.TooManyRequests,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val rateAgent = createAgent { model = model(rate); maxRetries = 2 }
        assertFailsWith<RateLimitException> { rateAgent.invoke("hi") }
        assertEquals(3, rateCalls)
    }

    @Test
    fun `error messages never contain the api key`() = runTest {
        val chatModel = model(failing(HttpStatusCode.InternalServerError, body = "test-key leaked"))
        val error = assertFailsWith<ProviderException> { chatModel.complete(request(chatModel)) }
        assertTrue(!error.message!!.contains("test-key"), error.message)
    }
}
