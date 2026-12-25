package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.cio.CIOEngineConfig
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.withTimeout

/** The adapter's own client gives up a connection that stays silent for its socket timeout, shortened here from 10 minutes. */
class SilentConnectionTimeoutTest {
    private class Provider(answer: (Socket) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val connections = AtomicInteger()
        val url = "http://127.0.0.1:${server.localPort}/v1"

        init {
            thread(isDaemon = true) {
                while (true) {
                    val socket = runCatching { server.accept() }.getOrNull() ?: break
                    connections.incrementAndGet()
                    thread(isDaemon = true) { runCatching { answer(socket) } }
                }
            }
        }

        override fun close() = server.close()
    }

    @Suppress("UNCHECKED_CAST")
    private fun model(provider: Provider, socketTimeoutMillis: Long) = openAi(model = "m", apiKey = ApiKey("k"), baseUrl = provider.url) {
        (this as HttpClientConfig<CIOEngineConfig>).engine { endpoint.socketTimeout = socketTimeoutMillis }
    }

    private fun request(model: OpenAiChatModel) = ModelRequest(model = model, messages = listOf(Message.User("hi")))

    private fun Socket.send(text: String) = getOutputStream().run {
        write(text.toByteArray())
        flush()
    }

    private fun Socket.sendEvent(json: String) {
        val event = "data: $json\n\n"
        send("${event.length.toString(16)}\r\n$event\r\n")
    }

    private fun Socket.openStream() =
        send("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n")

    private fun assertSilence(failure: ProviderException) {
        assertNull(failure.statusCode)
        assertTrue("Could not reach provider at" in failure.message.orEmpty(), failure.message)
        val causes = generateSequence(failure.cause) { it.cause }.toList()
        assertTrue(causes.any { it is SocketTimeoutException }, causes.toString())
    }

    @Test
    fun `a provider that never answers fails the call, and the agent retries it as a network failure`() = runBlocking {
        Provider { Thread.sleep(60_000) }.use { provider ->
            model(provider, socketTimeoutMillis = 300).use { chat ->
                assertSilence(assertFailsWith<ProviderException> { chat.complete(request(chat)) })
                assertEquals(1, provider.connections.get())
                val agent = createAgent {
                    model = chat
                    maxRetries = 1
                }
                assertSilence(assertFailsWith<ProviderException> { agent.invoke("hi") })
                assertEquals(3, provider.connections.get())
            }
        }
    }

    @Test
    fun `a stream that goes silent after its first chunk fails the collection`() = runBlocking {
        Provider {
            it.openStream()
            it.sendEvent("""{"choices":[{"delta":{"content":"hel"}}]}""")
            Thread.sleep(60_000)
        }.use { provider ->
            model(provider, socketTimeoutMillis = 300).use { chat ->
                val text = StringBuilder()
                assertSilence(assertFailsWith<ProviderException> { chat.stream(request(chat)).collect { text.append(it.textDelta) } })
                assertEquals("hel", text.toString())
            }
        }
    }

    @Test
    fun `a stream that keeps sending outlives the limit, which bounds silence and not the call`() = runBlocking {
        Provider {
            it.openStream()
            repeat(10) { _ ->
                Thread.sleep(150)
                it.sendEvent("""{"choices":[{"delta":{"content":"a"}}]}""")
            }
            it.sendEvent("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""")
            it.sendEvent("[DONE]")
            it.send("0\r\n\r\n")
        }.use { provider ->
            model(provider, socketTimeoutMillis = 1_000).use { chat ->
                assertEquals("a".repeat(10), chat.stream(request(chat)).toList().joinToString("") { it.textDelta })
            }
        }
    }

    /**
     * Reads what the client sends until the connection ends, then says how it ended; [arrived] completes with the
     * first byte. A read that fails with a SocketException, a reset among others, is an end as well: the text keeps its
     * message, and no test here tells one end from another. A read that fails in any other way, as one that timed out on
     * a connection still open, is no end, and [ended] fails with it.
     */
    private fun Socket.awaitEnd(arrived: CompletableDeferred<Unit>, ended: CompletableDeferred<String>) {
        val input = getInputStream()
        try {
            if (input.read() == -1) {
                ended.complete("end of stream before any request")
            } else {
                arrived.complete(Unit)
                while (input.read() != -1) Unit
                ended.complete("end of stream")
            }
        } catch (failure: SocketException) {
            ended.complete("failed read: ${failure::class.simpleName}: ${failure.message}")
        } catch (failure: IOException) {
            ended.completeExceptionally(failure)
        }
    }

    @Test
    fun `cancelling a call that waits for the answer closes its connection`() = runBlocking {
        val arrived = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<String>()
        Provider { it.awaitEnd(arrived, ended) }.use { provider ->
            model(provider, socketTimeoutMillis = 30_000).use { chat ->
                val call = launch(Dispatchers.IO) { chat.complete(request(chat)) }
                withTimeout(10.seconds) { arrived.await() }

                call.cancelAndJoin()

                // The server sees the connection end, by an end of stream or a failed read, long before the socket limit.
                withTimeout(10.seconds) { ended.await() }
                assertEquals(1, provider.connections.get())
            }
        }
    }

    @Test
    fun `cancelling the collector of a stream closes its connection`() = runBlocking {
        val arrived = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<String>()
        val first = CompletableDeferred<String>()
        Provider {
            it.openStream()
            it.sendEvent("""{"choices":[{"delta":{"content":"hel"}}]}""")
            it.awaitEnd(arrived, ended)
        }.use { provider ->
            model(provider, socketTimeoutMillis = 30_000).use { chat ->
                val collecting = launch(Dispatchers.IO) { chat.stream(request(chat)).collect { first.complete(it.textDelta) } }
                assertEquals("hel", withTimeout(10.seconds) { first.await() })

                collecting.cancelAndJoin()

                withTimeout(10.seconds) { ended.await() }
                assertEquals(1, provider.connections.get())
            }
        }
    }
}
