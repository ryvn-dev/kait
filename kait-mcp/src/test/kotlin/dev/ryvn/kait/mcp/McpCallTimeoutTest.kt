package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.HttpClient
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.engine.embeddedServer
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
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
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

/** How one call ended: after how long, what the model read of it, and the write's step. */
@OptIn(ExperimentalKaitApi::class)
private class Ended(val after: Duration, val read: Message.ToolOutput?, val step: StepRecord?)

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
    ): Ended = coroutineScope {
        fun limit(by: GivesUp) = givesUp?.takeIf { it.first == by }?.second
        val imported = mcpTools<Unit>(client, readOnly = setOf("search"), callTimeout = limit(GivesUp.CallTimeout) ?: callTimeout) { _, _, _ ->
            ToolDecision.Allow
        }
        val replies = FakeModel.ofSteps(FakeStep.toolCall(tool), FakeStep.reply("done"))
        val store = InMemoryExecutionStore()
        val agent = createAgent<Unit> {
            model = replies
            executionStore = store
            timeout = limit(GivesUp.RunTimeout) ?: 300.seconds
            toolCallTimeout = limit(GivesUp.ToolCallTimeout)
            tools { addAll(imported) }
        }
        val began = clock.markNow()
        val turn = async { runCatching { agent.start("go", Unit, "r1", owner = null) } }
        limit(GivesUp.Caller)?.let { delay(it); turn.cancel() }
        turn.join()
        val read = replies.requests.last().messages.filterIsInstance<Message.ToolOutput>().singleOrNull()
        Ended(began.elapsedNow(), read, store.loadRun("r1")!!.steps.singleOrNull())
    }

    private suspend fun overHttp(takes: Duration, hangsOnceCalled: Boolean = false, block: suspend CoroutineScope.(url: String) -> Unit) {
        val hangs = AtomicBoolean()
        val http = embeddedServer(ServerCIO, port = 0, host = "127.0.0.1") {
            intercept(ApplicationCallPipeline.Plugins) { if (hangs.get()) awaitCancellation() }
            mcpStreamableHttp { server(takes) { hangs.set(hangsOnceCalled) } }
        }.start(wait = false)
        try {
            coroutineScope { block("http://127.0.0.1:${http.engine.resolvedConnectors().first().port}/mcp") }
        } finally {
            http.stop(0, 0)
        }
    }

    private suspend fun HttpClient.connected(url: String): Client =
        Client(Implementation(name = "kait-test", version = "1.0.0")).also { it.connect(StreamableHttpClientTransport(this, url)) }

    private suspend fun served(count: Int): List<String> {
        withTimeout(30.seconds) { while (served.size < count) delay(20.milliseconds) }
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
                tool == "book" -> "KAIT-E123"
                else -> if (by == GivesUp.CallTimeout) "KAIT-E104" else "KAIT-E113"
            }
            if (toldTheModel == null) assertNull(ended.read, "$tool $by") else assertTrue(toldTheModel in ended.read!!.text, ended.read.text)
        }
    }

    // In real time, because Ktor's timer runs in GlobalScope.
    @Test
    fun `current behaviour - over HTTP the CIO engine ends a call of 20 seconds at 15, under a callTimeout of a minute`() =
        runBlocking<Unit>(Dispatchers.Default) {
            HttpClient(ClientCIO).use { default ->
                HttpClient(ClientCIO) { engine { requestTimeout = 75_000 } }.use { longer ->
                    overHttp(takes = 20.seconds) { url ->
                        val write = async { call(default.connected(url), "book") }
                        val read = async { call(default.connected(url), "search") }
                        val waited = async { call(longer.connected(url), "book") }

                        for (ended in listOf(write.await(), read.await())) {
                            assertTrue(ended.after >= 15.seconds && ended.after < 20.seconds, "${ended.after}")
                            assertTrue("""MCP error -32603: "Error while sending message: Request timeout has expired""" in ended.read!!.text, ended.read.text)
                        }
                        assertTrue("KAIT-E123" in write.await().read!!.text)
                        assertIs<StepRecord.Started>(write.await().step)
                        assertTrue("KAIT-E104" in read.await().read!!.text)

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
            overHttp(takes = 20.seconds) { url ->
                val ended = GivesUp.entries.map { by -> async { call(http.connected(url), "book", givesUp = by to 1.seconds) } }
                for (call in ended) assertIs<StepRecord.Started>(call.await().step)
                assertEquals(List(4) { "book cancelled" }, served(4))
            }
        }
    }

    @Test
    fun `current behaviour - a server that stops answering holds a call past every limit of Kait, until the HTTP client gives up`() =
        runBlocking<Unit>(Dispatchers.Default) {
            HttpClient(ClientCIO) { engine { requestTimeout = 3_000 } }.use { http ->
                val ended = GivesUp.entries.map { by ->
                    async {
                        lateinit var ended: Ended
                        overHttp(takes = 20.seconds, hangsOnceCalled = true) { url ->
                            ended = call(http.connected(url), "book", givesUp = by to 1.seconds)
                        }
                        by to ended
                    }
                }
                for ((by, call) in ended.map { it.await() }) {
                    assertTrue(call.after >= 3.5.seconds, "$by: ${call.after}")
                    assertIs<StepRecord.Started>(call.step, "$by")
                }
            }
        }
}
