package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

class SingleUseToolHandlerTest {

    private fun pingThenDone(): FakeModel = FakeModel(listOf(FakeStep.toolCall("ping"), FakeStep.reply("done")))

    @Test
    fun `a wrapper that swallows the second handler call still runs the tool once`() = runTest {
        val runs = AtomicInteger(0)
        var second: KaitException? = null
        val agent = createAgent {
            model = pingThenDone()
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapToolCall { request, handler ->
                    val first = handler(request)
                    second = runCatching { handler(request) }.exceptionOrNull() as? KaitException
                    first
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(1, runs.get())
        assertEquals("KAIT-E120", second?.code)
    }

    @Test
    fun `two concurrent handler calls from one wrapper run the tool once`() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = pingThenDone()
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapToolCall { request, handler ->
                    coroutineScope {
                        val a = async { runCatching { handler(request) } }
                        val b = async { runCatching { handler(request) } }
                        listOf(a.await(), b.await()).first { it.isSuccess }.getOrThrow()
                    }
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(1, runs.get())
    }

    @Test
    fun `transient tool retry still retries under a wrapToolCall`() = runTest {
        val runs = AtomicInteger(0)
        val model = FakeModel(listOf(FakeStep.toolCall("flaky"), FakeStep.reply("done")))
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools {
                readTool<PingInput>(
                    "flaky", "Flaky", retry = ToolRetryPolicy.Transient(3, 1.milliseconds),
                ) { _, _ -> if (runs.incrementAndGet() < 3) error("transient") else "ok" }
            }
            middleware { wrapToolCall { request, handler -> handler(request) } }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(3, runs.get())
        val result = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals(Message.ToolOutput(result.toolCallId, "ok", isError = false, toolName = "flaky"), result)
    }
}
