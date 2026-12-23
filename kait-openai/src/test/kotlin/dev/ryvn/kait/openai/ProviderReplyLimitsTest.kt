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
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.net.ProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How much of a reply the adapter reads, and which unreadable replies are not asked for again. */
class ProviderReplyLimitsTest {
    private var calls = 0

    private fun model(contentType: String, status: HttpStatusCode = HttpStatusCode.OK, body: () -> ByteReadChannel) = OpenAiChatModel(
        apiKey = ApiKey("test-key"),
        model = "m",
        httpClient = HttpClient(
            MockEngine {
                calls++
                respond(body(), status, headersOf(HttpHeaders.ContentType, contentType))
            },
        ) { expectSuccess = false },
    )

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("hi")))

    private fun letters(count: Long): ByteArray = ByteArray(count.toInt()) { 'a'.code.toByte() }

    @Test
    fun `a reply over 32 MiB is refused once, and one at the limit is read`() = runBlocking {
        val frame = """{"choices":[{"message":{"content":""},"finish_reason":"stop"}]}"""
        val (start, end) = frame.split("\"\"").let { (a, b) -> "$a\"".toByteArray() to "\"$b".toByteArray() }
        val fits = MAX_REPLY_BYTES - start.size - end.size

        val full = model("application/json") { ByteReadChannel(start + letters(fits) + end) }
        assertEquals(fits, full.complete(request(full)).message.text.length.toLong())

        calls = 0
        val over = model("application/json") { ByteReadChannel(start + letters(fits + 1) + end) }
        val error = assertFailsWith<ProviderException> { createAgent { model = over }.invoke("hi") }
        assertTrue("a reply of more than 32 MiB" in error.message!!, error.message)
        assertEquals(1, calls)
    }

    @Test
    fun `a stream event over 16 MiB is refused, in one line or in many`() = runBlocking {
        val oneLine = "data: ".toByteArray() + letters(MAX_STREAM_EVENT_BYTES) + "\n\n".toByteArray()
        val half = "data: ".toByteArray() + letters(MAX_STREAM_EVENT_BYTES / 2) + "\n".toByteArray()
        for (body in listOf(oneLine, half + half + "\n".toByteArray())) {
            val chat = model("text/event-stream") { ByteReadChannel(body) }
            val error = assertFailsWith<ProviderException> { chat.stream(request(chat)).toList() }
            assertTrue("a stream event of more than 16 MiB" in error.message!!, error.message)
            assertIs<ProtocolException>(error.cause)
        }
    }

    @Test
    fun `an error body over 1 MiB still fails with its status`() = runBlocking {
        val chat = model("text/html", HttpStatusCode.BadGateway) { ByteReadChannel(letters(MAX_ERROR_BYTES * 2)) }
        val error = assertFailsWith<ProviderException> { chat.complete(request(chat)) }
        assertEquals(502, error.statusCode)
        assertTrue("body length $MAX_ERROR_BYTES chars" in error.message!!, error.message)
    }

    @Test
    fun `a reply in another format is not asked for again, and one without an answer is`() = runBlocking {
        val otherFormats = listOf("<html>Sign in</html>", "[]", """{"choices":[{"text":"old"}]}""", """{"choices":[{"message":{"content":7}}]}""")
        for (body in otherFormats) {
            calls = 0
            val chat = model("application/json") { ByteReadChannel(body) }
            val error = assertFailsWith<ProviderException>(body) { createAgent { model = chat }.invoke("hi") }
            assertEquals(1, calls, body)
            assertNull(error.statusCode, body)
            assertTrue("Chat Completions format" in error.message!!, error.message)
        }
        calls = 0
        val empty = model("application/json") { ByteReadChannel("""{"choices":[]}""") }
        assertFailsWith<ProviderException> { createAgent { model = empty; maxRetries = 1 }.invoke("hi") }
        assertEquals(2, calls)
    }

    @Test
    fun `the last line of a stream may lack its line break`() = runBlocking {
        val chat = model("text/event-stream") {
            ByteReadChannel("""data: {"choices":[{"delta":{"content":"hi"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]")
        }
        assertEquals("hi", chat.stream(request(chat)).toList().joinToString("") { it.textDelta })
    }
}
