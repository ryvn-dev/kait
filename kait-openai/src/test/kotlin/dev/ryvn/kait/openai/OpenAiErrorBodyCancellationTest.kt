package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class OpenAiErrorBodyCancellationTest {
    private class Hung(val model: OpenAiChatModel, val responded: CompletableDeferred<Unit>)

    /** A 500 whose error body starts but never ends, so reading it suspends until the caller cancels. */
    private fun hungErrorBody(expectSuccess: Boolean): Hung {
        val responded = CompletableDeferred<Unit>()
        val engine = MockEngine {
            val body = ByteChannel(autoFlush = true)
            body.writeStringUtf8("{\"error\":{\"message\":\"upstream ")
            responded.complete(Unit)
            respond(body, HttpStatusCode.InternalServerError, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("test-key"),
            model = "gpt-6-luna",
            httpClient = HttpClient(engine) { this.expectSuccess = expectSuccess },
        )
        return Hung(model, responded)
    }

    private fun assertCancelledDuringErrorBody(expectSuccess: Boolean, call: suspend (OpenAiChatModel) -> Unit) =
        runBlocking {
            val hung = hungErrorBody(expectSuccess)
            var thrown: Throwable? = null
            val job = launch {
                try {
                    call(hung.model)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            withTimeout(10.seconds) { hung.responded.await() }
            delay(200)
            assertTrue(job.isActive, "the call finished before it was cancelled: $thrown")
            withTimeout(10.seconds) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertIs<CancellationException>(thrown, "cancelling while the error body is read must not become a provider error")
        }

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("hi")))

    @Test
    fun `cancel while complete reads an error body stays cancelled`() {
        assertCancelledDuringErrorBody(expectSuccess = false) { it.complete(request(it)) }
    }

    @Test
    fun `cancel while stream reads an error body stays cancelled`() {
        assertCancelledDuringErrorBody(expectSuccess = false) { it.stream(request(it)).toList() }
    }

    @Test
    fun `cancel while an expectSuccess client reads an error body stays cancelled`() {
        assertCancelledDuringErrorBody(expectSuccess = true) { it.complete(request(it)) }
        assertCancelledDuringErrorBody(expectSuccess = true) { it.stream(request(it)).toList() }
    }
}
