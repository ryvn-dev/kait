package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.HttpSendPipeline
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.httpMethod
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.server.cio.CIO as ServerCIO

/** One end of an in-process connection: what it sends reaches [peer] as the JSON text a real connection carries. */
private class LocalEnd : Transport {
    lateinit var peer: LocalEnd
    private var receive: suspend (JSONRPCMessage) -> Unit = {}
    private var closed: () -> Unit = {}

    override suspend fun start() = Unit
    override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
        val text = McpJson.encodeToString(JSONRPCMessage.serializer(), message)
        peer.receive(McpJson.decodeFromString(JSONRPCMessage.serializer(), text))
    }
    override suspend fun close() = closed()
    override fun onClose(block: () -> Unit) { closed = block }
    override fun onError(block: (Throwable) -> Unit) = Unit
    override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) { receive = block }
}

/** What of Kait's side ends a call before its server answers. */
private enum class GivesUp { CallTimeout, RunTimeout, ToolCallTimeout, Caller }

/** How one call ended: after how long, what the model read of it, what the developer is told of its failure, and the write's step. */
@OptIn(ExperimentalKaitApi::class)
private class Ended(val after: Duration, val read: Message.ToolOutput?, val reported: String?, val step: StepRecord?)

/** Who ends a call of an MCP tool, after how long, and what its server is told. `book` is a write, `search` a read. */
@OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)
class McpCallTimeoutTest {
    private val served = CopyOnWriteArrayList<String>()

    private fun server(takes: Duration, context: CoroutineContext = Dispatchers.Default, onCall: () -> Unit = {}) = Server(
        Implementation(name = "booking", version = "1.0.0"),
        ServerOptions(ServerCapabilities(tools = ServerCapabilities.Tools()), handlerCoroutineContext = context),
        instructions = "",
    ).apply {
        for (name in listOf("book", "search")) addTool(name, "Tool $name", ToolSchema(properties = buildJsonObject { })) {
            onCall()
            try {
                delay(takes)
            } catch (e: CancellationException) {
                served += "$name cancelled"
                throw e
            }
            served += "$name finished"
            CallToolResult(content = listOf(TextContent("result of $name")))
        }
    }

    private suspend fun TestScope.local(takes: Duration): Client {
        val context = StandardTestDispatcher(testScheduler)
        val (near, far) = LocalEnd() to LocalEnd()
        near.peer = far
        far.peer = near
        server(takes, context).createSession(far)
        val client = Client(Implementation(name = "kait-test", version = "1.0.0"), ClientOptions(handlerCoroutineContext = context))
        client.connect(near)
        return client
    }

    private suspend fun call(
        client: Client,
        tool: String,
        callTimeout: Duration? = 60.seconds,
        givesUp: Pair<GivesUp, Duration>? = null,
        clock: TimeSource = TimeSource.Monotonic,
        onAllowed: () -> Unit = {},
    ): Ended = coroutineScope {
        fun limit(by: GivesUp) = givesUp?.takeIf { it.first == by }?.second
        val imported = mcpTools<Unit>(client, readOnly = setOf("search"), callTimeout = limit(GivesUp.CallTimeout) ?: callTimeout) { _, _, _ ->
            onAllowed()
            ToolDecision.Allow
        }
        val replies = FakeModel.ofSteps(FakeStep.toolCall(tool), FakeStep.reply("done"))
        val store = InMemoryExecutionStore()
        var reported: String? = null
        val agent = createAgent<Unit> {
            model = replies
            executionStore = store
            timeout = limit(GivesUp.RunTimeout) ?: 300.seconds
            toolCallTimeout = limit(GivesUp.ToolCallTimeout)
            onToolError = { _, error -> reported = error.message }
            tools { addAll(imported) }
        }
        val began = clock.markNow()
        val turn = async { runCatching { agent.start("go", Unit, "r1", owner = null) } }
        limit(GivesUp.Caller)?.let { delay(it); turn.cancel() }
        turn.join()
        val read = replies.requests.last().messages.filterIsInstance<Message.ToolOutput>().singleOrNull()
        Ended(began.elapsedNow(), read, reported, store.loadRun("r1")!!.steps.singleOrNull())
    }

    /** An MCP server over HTTP on this machine and what it was [asked]: the MCP method of a request, or its HTTP method. */
    private class Site(val url: String, val asked: List<String>, val gateway: Gateway)

    /** What stands before the server; once [answers] is set, every POST gets that and does not reach the server. */
    private class Gateway {
        @Volatile
        var answers: (suspend ApplicationCall.() -> Unit)? = null

        @Volatile
        var answered = false
    }

    private suspend fun overHttp(takes: Duration, hangsOnceCalled: Boolean = false, block: suspend CoroutineScope.(Site) -> Unit) {
        val hangs = AtomicBoolean()
        val asked = CopyOnWriteArrayList<String>()
        val gateway = Gateway()
        val http = embeddedServer(ServerCIO, port = 0, host = "127.0.0.1") {
            intercept(ApplicationCallPipeline.Plugins) {
                if (context.request.httpMethod == HttpMethod.Get) asked += "GET"
                if (hangs.get()) {
                    asked += Regex("\"method\":\"([^\"]+)\"").find(context.receiveText())?.groupValues?.get(1).orEmpty()
                    awaitCancellation()
                }
                gateway.answers?.takeIf { context.request.httpMethod == HttpMethod.Post }?.let { answer ->
                    gateway.answered = true
                    context.answer()
                    finish()
                }
            }
            mcpStreamableHttp { server(takes) { hangs.set(hangsOnceCalled) } }
        }.start(wait = false)
        try {
            coroutineScope { block(Site("http://127.0.0.1:${http.engine.resolvedConnectors().first().port}/mcp", asked, gateway)) }
        } finally {
            // Not stop(): it blocks its thread, and servers that stop at once can then hold every thread that the calls under test
            // and the end of the servers themselves need. stopSuspend() does that blocking on the IO dispatcher and suspends here.
            // NonCancellable: the server is stopped also when this call was cancelled.
            withContext(NonCancellable) { http.stopSuspend(0, 0) }
        }
    }

    private suspend fun HttpClient.connected(url: String): Client =
        Client(Implementation(name = "kait-test", version = "1.0.0")).also { it.connect(StreamableHttpClientTransport(this, url)) }

    private suspend fun waitUntil(met: () -> Boolean) = withTimeout(30.seconds) { while (!met()) delay(20.milliseconds) }

    private suspend fun served(count: Int): List<String> {
        waitUntil { served.size >= count }
        return served.sorted()
    }

    @Test
    fun `a call of 20 seconds is waited for in process, with callTimeout at a minute or left out`() {
        for (tool in listOf("book", "search")) for (callTimeout in listOf(60.seconds, null)) runTest {
            val ended = call(local(takes = 20.seconds), tool, callTimeout, clock = testTimeSource)
            assertEquals(20.seconds, ended.after)
            assertEquals("result of $tool" to false, ended.read?.let { it.text to it.isError })
            if (tool == "book") assertIs<StepRecord.Completed>(ended.step) else assertNull(ended.step)
        }
        assertEquals(listOf("book finished", "book finished", "search finished", "search finished"), served.toList())
    }

    @Test
    fun `a call ended by a limit of Kait or by its caller is cancelled on the server, and a write stays unknown`() {
        for (tool in listOf("book", "search")) for (by in GivesUp.entries) runTest {
            served.clear()
            val ended = call(local(takes = 20.seconds), tool, givesUp = by to 5.seconds, clock = testTimeSource)
            delay(30.seconds)
            assertEquals(5.seconds, ended.after, "$tool $by")
            assertEquals(listOf("$tool cancelled"), served.toList(), "$tool $by")
            if (tool == "book") assertIs<StepRecord.Started>(ended.step, "$by") else assertNull(ended.step, "$by")
            val toldTheModel = when {
                by == GivesUp.RunTimeout || by == GivesUp.Caller -> null
                tool == "book" -> TOLD_UNKNOWN
                else -> if (by == GivesUp.CallTimeout) "KAIT-E104" else "KAIT-E113"
            }
            if (toldTheModel == null) assertNull(ended.read, "$tool $by") else assertTrue(toldTheModel in ended.read!!.text, ended.read.text)
        }
    }

    // In real time, because Ktor's timer runs in GlobalScope.
    @Test
    fun `current behaviour - over HTTP the CIO engine ends a call of 20 seconds at 15, unless the client has kaitMcpTimeouts`() =
        runBlocking<Unit>(Dispatchers.Default) {
            HttpClient(ClientCIO).use { default ->
                HttpClient(ClientCIO) { kaitMcpTimeouts(longest = 60.seconds) }.use { raised ->
                    overHttp(takes = 20.seconds) { site ->
                        val write = async { call(default.connected(site.url), "book") }
                        val read = async { call(default.connected(site.url), "search") }
                        val waited = async { call(raised.connected(site.url), "book") }

                        val said = "The HTTP client of the MCP connection ended the call at its own time limit, before callTimeout " +
                            "(1m). Build that HttpClient with kaitMcpTimeouts(longest = callTimeout)."
                        for ((ended, code) in listOf(write.await() to "KAIT-E123", read.await() to "KAIT-E104: MCP tool 'search' failed.")) {
                            assertTrue(ended.after >= 15.seconds && ended.after < 20.seconds, "${ended.after}")
                            val text = ended.reported!!
                            assertTrue(code in text && text.endsWith(said) && site.url !in text, text)
                        }
                        assertEquals(TOLD_UNKNOWN, write.await().read?.text)
                        assertTrue(read.await().read!!.text.endsWith(said), read.await().read?.text)
                        assertIs<StepRecord.Started>(write.await().step)

                        assertEquals("result of book", waited.await().read?.text)
                        assertIs<StepRecord.Completed>(waited.await().step)
                        // The server was not told that the two calls had ended, and carried them out.
                        assertEquals(listOf("book finished", "book finished", "search finished"), served(3))
                    }
                }
            }
        }

    @Test
    fun `over HTTP too, a call ended by a limit of Kait or by its caller is cancelled on the server`() = runBlocking<Unit>(Dispatchers.Default) {
        HttpClient(ClientCIO).use { http ->
            overHttp(takes = 20.seconds) { site ->
                val ended = GivesUp.entries.map { by -> async { call(http.connected(site.url), "book", givesUp = by to 1.seconds) } }
                for (call in ended) assertIs<StepRecord.Started>(call.await().step)
                assertEquals(List(4) { "book cancelled" }, served(4))
            }
        }
    }

    @Test
    fun `a call to a server that stops answering ends at the limits of Kait, under an HTTP client without one`() =
        runBlocking<Unit>(Dispatchers.Default) {
            HttpClient(ClientCIO) { engine { requestTimeout = 0 } }.use { http ->
                val calls = GivesUp.entries.flatMap { by -> listOf("book", "search").map { it to by } }.map { (tool, by) ->
                    async {
                        overHttp(takes = 20.seconds, hangsOnceCalled = true) { site ->
                            val ended = call(http.connected(site.url), tool, givesUp = by to 1.seconds)
                            assertTrue(ended.after >= 1.seconds && ended.after < 3.seconds, "$tool $by: ${ended.after}")
                            if (tool == "book") assertIs<StepRecord.Started>(ended.step, "$by") else assertNull(ended.step, "$by")
                            waitUntil { "notifications/cancelled" in site.asked }
                        }
                    }
                }
                calls.forEach { it.await() }
            }
        }

    /** A call of `book` whose request gets [answer] in place of what the server would say. */
    private suspend fun booked(callTimeout: Duration, answer: suspend ApplicationCall.() -> Unit): Ended {
        lateinit var ended: Ended
        HttpClient(ClientCIO) { engine { requestTimeout = 0 } }.use { http ->
            overHttp(takes = 1.milliseconds) { site ->
                ended = call(http.connected(site.url), "book", callTimeout, onAllowed = { site.gateway.answers = answer })
                assertTrue(site.gateway.answered && served.isEmpty(), "$served")
            }
        }
        return ended
    }

    private fun assertUnknown(ended: Ended) {
        assertIs<StepRecord.Started>(ended.step)
        assertEquals(true to TOLD_UNKNOWN, ended.read?.let { it.isError to it.text })
        assertTrue("KAIT-E123" in ended.reported.orEmpty(), ended.reported)
    }

    @Test
    fun `a write that is answered with HTTP 503 is unknown and not failed`() = runBlocking<Unit>(Dispatchers.Default) {
        val ended = booked(callTimeout = 30.seconds) { respond(HttpStatusCode.ServiceUnavailable, "no server is ready") }

        assertUnknown(ended)
        assertTrue(ended.after < 30.seconds, "${ended.after}")
    }

    @Test
    fun `a write whose event stream ends without a reply is unknown at callTimeout and not failed`() = runBlocking<Unit>(Dispatchers.Default) {
        val ended = booked(callTimeout = 2.seconds) { respondText(": open\n\n", ContentType.Text.EventStream) }

        assertUnknown(ended)
        assertTrue(ended.after >= 2.seconds && ended.after < 10.seconds, "${ended.after}")
    }

    @Test
    fun `kaitMcpTimeouts raises the limits of a client and keeps longer ones`() = runBlocking<Unit> {
        suspend fun limits(configure: HttpClientConfig<*>.() -> Unit): Pair<Long?, Long?> {
            var seen: HttpTimeoutConfig? = null
            HttpClient(ClientCIO, configure).use { http ->
                http.sendPipeline.intercept(HttpSendPipeline.Before) {
                    seen = context.getCapabilityOrNull(HttpTimeoutCapability)
                    throw CancellationException("the request is not sent")
                }
                assertFailsWith<CancellationException> { http.get("http://127.0.0.1/") }
            }
            return seen?.requestTimeoutMillis to seen?.socketTimeoutMillis
        }

        assertEquals(75_000L to 75_000L, limits { kaitMcpTimeouts(longest = 60.seconds) })
        assertEquals(75_000L to 90_000L, limits {
            install(HttpTimeout) { requestTimeoutMillis = 5_000; socketTimeoutMillis = 90_000 }
            kaitMcpTimeouts(longest = 60.seconds)
        })
        for (bad in listOf(Duration.ZERO, (-1).seconds, 25.hours, Duration.INFINITE)) {
            val error = assertFailsWith<KaitConfigurationException> { HttpClient(ClientCIO) { kaitMcpTimeouts(longest = bad) } }
            assertTrue(error.code == "KAIT-E216" && "but was $bad" in error.message!!, error.message)
        }
    }

    @Test
    fun `with raised limits a request to a server that hangs still ends, and a silent stream is opened again`() =
        runBlocking<Unit>(Dispatchers.Default) {
            HttpClient(ClientCIO) {
                install(SSE)
                limitsOver(longest = 1.seconds, margin = 1.seconds)
            }.use { http ->
                overHttp(takes = 100.milliseconds) { site ->
                    val client = http.connected(site.url)
                    waitUntil { site.asked.count { it == "GET" } >= 2 }
                    assertEquals("result of search", call(client, "search").read?.text)
                }
                overHttp(takes = 20.seconds, hangsOnceCalled = true) { site ->
                    val began = TimeSource.Monotonic.markNow()
                    val error = assertFailsWith<McpException> { http.connected(site.url).callTool("book", emptyMap()) }
                    assertTrue(error.isHttpClientLimit() && began.elapsedNow() < 10.seconds, "$error")
                }
            }
        }
}
