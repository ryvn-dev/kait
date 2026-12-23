package dev.ryvn.kait.openai

import com.sun.net.httpserver.HttpServer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import org.slf4j.event.Level
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a call says about itself: Kait's User-Agent to the provider, and the provider's request id to the operator. */
class ProviderCallIdentityTest {
    private val answer = """{"choices":[{"message":{"content":"ok"},"finish_reason":"stop"}]}"""

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun model(status: HttpStatusCode, requestId: String): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("sk-key-secret"),
        model = "gpt-6-luna",
        httpClient = HttpClient(
            MockEngine {
                val body = if (status == HttpStatusCode.OK) answer else """{"error":{"message":"reply-secret"}}"""
                respond(body, status, headersOf("x-request-id", requestId))
            },
        ) { expectSuccess = false },
    )

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("question-secret")))

    @Test
    fun `a refused call names the provider's request id in its message and in one INFO line`() = runBlocking {
        for (status in listOf(HttpStatusCode.InternalServerError, HttpStatusCode.TooManyRequests)) {
            CapturedLogs.clear()
            val chat = model(status, "req_12ab-3")
            val error = assertFailsWith<KaitException> { chat.complete(request(chat)) }
            assertTrue(error is ProviderException || error is RateLimitException)
            assertTrue("(request id req_12ab-3)" in error.message!!, error.message)
            val line = CapturedLogs.from("dev.ryvn.kait.openai").single()
            assertEquals(Level.INFO, line.level)
            assertEquals("req_12ab-3", line.keyValues["requestId"])
            assertEquals(status.value, line.keyValues["status"])
            for (secret in listOf("sk-key-secret", "question-secret", "reply-secret")) {
                assertFalse(secret in line.toString(), line.toString())
            }
        }
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `a failed call carries the provider's request id, refused or answered with an error or an unreadable body`() = runBlocking {
        val refused = model(HttpStatusCode.InternalServerError, "req_1")
        assertEquals("req_1", assertFailsWith<ProviderException> { refused.complete(request(refused)) }.requestId)
        for (body in listOf("""{"error":{"message":"overloaded"}}""", "not json", "data: {\"error\":{\"message\":\"overloaded\"}}\n\n", "data: {\n\n")) {
            val chat = OpenAiChatModel(
                apiKey = ApiKey("sk-key-secret"),
                model = "gpt-6-luna",
                httpClient = HttpClient(MockEngine { respond(body, HttpStatusCode.OK, headersOf("x-request-id", "req_2")) }) { expectSuccess = false },
            )
            val failure = assertFailsWith<ProviderException>(body) {
                if (body.startsWith("data:")) chat.stream(request(chat)).collect { } else chat.complete(request(chat))
            }
            assertEquals("req_2", failure.requestId, body)
        }
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `a failure of the caller's own collector is passed on as it is`() = runBlocking {
        val body = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}\n\ndata: [DONE]\n\n"
        val chat = OpenAiChatModel(
            apiKey = ApiKey("sk-key-secret"),
            model = "gpt-6-luna",
            httpClient = HttpClient(MockEngine { respond(body, HttpStatusCode.OK, headersOf("x-request-id", "req_3")) }) { expectSuccess = false },
        )
        val own = ProviderException(400, "another provider's failure")
        assertSame(own, assertFailsWith<ProviderException> { chat.stream(request(chat)).collect { throw own } })
        assertNull(own.requestId)
    }

    @Test
    fun `an answered call logs its request id at DEBUG`() = runBlocking {
        val chat = model(HttpStatusCode.OK, "req_9")
        chat.complete(request(chat))
        val line = CapturedLogs.from("dev.ryvn.kait.openai").single()
        assertEquals(Level.DEBUG, line.level)
        assertEquals("req_9", line.keyValues["requestId"])
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `a header that is not a plain id is neither logged nor put in the message`() = runBlocking {
        for (value in listOf("two words", "a".repeat(129), "id\"quoted")) {
            val chat = model(HttpStatusCode.InternalServerError, value)
            val error = assertFailsWith<ProviderException> { chat.complete(request(chat)) }
            assertFalse("request id" in error.message!!, error.message)
            assertNull(error.requestId)
        }
        assertEquals(emptyList(), CapturedLogs.from("dev.ryvn.kait.openai"))
    }

    @Test
    fun `the client Kait creates names Kait, once, unless the caller sets a User-Agent`() = runBlocking {
        val agents = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            agents += exchange.requestHeaders["User-Agent"].orEmpty().joinToString("|")
            exchange.requestBody.readAllBytes()
            val body = answer.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            openAi(model = "m", baseUrl = baseUrl).use { it.complete(request(it)) }
            openAi(model = "m", baseUrl = baseUrl, configureClient = { install(UserAgent) { agent = "my-app/1" } })
                .use { it.complete(request(it)) }
            openAi(model = "m", baseUrl = baseUrl, configureClient = { defaultRequest { header(HttpHeaders.UserAgent, "my-app/2") } })
                .use { it.complete(request(it)) }
        } finally {
            server.stop(0)
        }
        assertTrue(Regex("kait(/.+)?").matches(agents.first()), agents.toString())
        assertEquals(listOf("my-app/1", "my-app/2"), agents.drop(1))
    }
}
