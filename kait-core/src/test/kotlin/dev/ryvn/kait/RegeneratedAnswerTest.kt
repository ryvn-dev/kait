@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.buildJsonObject

class RegeneratedAnswerTest {

    @Test
    fun `regenerating an answer in wrapModelCall does not rerun tools completed at earlier steps`() = runTest {
        val runs = AtomicInteger(0)
        val model = FakeModel(
            listOf(FakeStep.toolCall("ping"), FakeStep.reply("rejected"), FakeStep.reply("accepted")),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.text == "rejected") handler(request) else first
                }
            }
        }
        assertEquals("accepted", agent.invoke("go").text)
        assertEquals(1, runs.get())
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `tool calls of a response that wrapModelCall replaced never run`() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("ping"), FakeStep.reply("accepted")))
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.toolCalls.isNotEmpty()) handler(request) else first
                }
            }
        }
        assertEquals("accepted", agent.invoke("go").text)
        assertEquals(0, runs.get())
    }

    @Test
    fun `a regenerated answer counts both provider responses`() = runTest {
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("rejected answer"), FakeStep.reply("better answer")))
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.text == "rejected answer") handler(request) else first
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(2, result.providerAttempts)
        assertEquals(Usage(20, 10), result.usage)
    }

    @Test
    fun `regenerating with streamOnlyAcceptedText releases only the returned text`() = runTest {
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("rejected answer"), FakeStep.reply("better answer")))
            maxRetries = 0
            streamOnlyAcceptedText = true
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.text == "rejected answer") handler(request) else first
                }
            }
        }
        val events = agent.stream("go").toList()
        assertEquals("better answer", events.filterIsInstance<AgentEvent.Completed>().single().text)
        assertEquals(
            "better answer",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
    }

    @Test
    fun `a later model call that is retried does not run the finished write again`() = runTest {
        val writes = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel { _ ->
                when (calls.incrementAndGet()) {
                    1 -> ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "send", buildJsonObject { }))), finishReason = FinishReason.ToolCalls)
                    2 -> throw ProviderException(503, "busy")
                    else -> ModelResponse(Message.Assistant("sent once"))
                }
            }
            maxRetries = 1
            tools {
                writeTool<PingInput>("send", "Send", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                    writes.incrementAndGet()
                    "sent"
                }
            }
        }

        val result = agent.invoke("go")

        assertEquals("sent once", result.text)
        assertEquals(1, writes.get())
        assertEquals(3, calls.get())
        assertEquals(3, result.providerAttempts)
    }
}
