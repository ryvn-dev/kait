package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class HistoryCityInput(val city: String)

class ConversationHistoryAfterFailureTest {

    private fun assertProtocolValid(messages: List<Message>) {
        var pending = emptyList<String>()
        for (message in messages) {
            when (message) {
                is Message.ToolOutput -> {
                    assertTrue(
                        message.toolCallId in pending,
                        "orphan tool output ${message.toolCallId} in $messages",
                    )
                    pending = pending - message.toolCallId
                }
                is Message.Assistant -> {
                    assertEquals(
                        emptyList(),
                        pending,
                        "tool calls left unanswered before $message in $messages",
                    )
                    pending = message.toolCalls.map { it.id }
                }
                else -> assertEquals(
                    emptyList(),
                    pending,
                    "tool calls left unanswered before $message in $messages",
                )
            }
        }
        assertEquals(emptyList(), pending, "history ends with unanswered tool calls")
    }

    private fun cityArgs() = buildJsonObject { put("city", "Taipei") }

    @Test
    fun `tool error is saved as an error output and next history stays valid`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("explode", cityArgs()),
            FakeStep.reply("recovered"),
            FakeStep.reply("next answer"),
        )
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            tools {
                readTool<HistoryCityInput>("explode", "Always fails") { error("boom") }
            }
        }
        assertEquals("recovered", agent.invoke("go", conversationId = "c1").text)
        val saved = checkpointer.load("c1")
        assertEquals(4, saved.size)
        val output = saved.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertEquals("Error: KAIT-E104: Tool 'explode' failed; the details are kept from the model. Try another way, or tell the user it failed.", output.text)
        assertProtocolValid(saved)
        assertEquals("next answer", agent.invoke("again", conversationId = "c1").text)
        assertProtocolValid(model.requests.last().messages)
    }

    @Test
    fun `cancelled turn saves nothing and next history stays valid`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        checkpointer.save(
            "c1",
            listOf(Message.User("earlier"), Message.Assistant("earlier answer")),
        )
        val model = FakeModel { request ->
            if (request.messages.any { it is Message.User && it.text == "again" }) {
                ModelResponse(Message.Assistant("next answer"))
            } else {
                delay(10_000)
                ModelResponse(Message.Assistant("late"))
            }
        }
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
        }
        var cancelled = false
        val job = launch {
            try {
                agent.invoke("go", conversationId = "c1")
            } catch (e: CancellationException) {
                cancelled = true
            }
        }
        delay(100)
        job.cancel()
        job.join()
        assertTrue(cancelled)
        assertEquals(
            listOf("earlier", "earlier answer"),
            checkpointer.load("c1").map {
                when (it) {
                    is Message.User -> it.text
                    is Message.Assistant -> it.text
                    else -> it.toString()
                }
            },
        )
        assertEquals("next answer", agent.invoke("again", conversationId = "c1").text)
        assertProtocolValid(model.requests.last().messages)
    }

    @Test
    fun `cancelled tool call saves no unanswered call`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("slow", cityArgs()),
            FakeStep.reply("next answer"),
        )
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            tools {
                readTool<HistoryCityInput>("slow", "Slow") {
                    delay(10_000)
                    "done"
                }
            }
        }
        var cancelled = false
        val job = launch {
            try {
                agent.invoke("go", conversationId = "c1")
            } catch (e: CancellationException) {
                cancelled = true
            }
        }
        delay(100)
        job.cancel()
        job.join()
        assertTrue(cancelled)
        assertEquals(emptyList(), checkpointer.load("c1"))
        assertEquals("next answer", agent.invoke("again", conversationId = "c1").text)
        assertProtocolValid(model.requests.last().messages)
    }

    @Test
    fun `maxSteps turn saves nothing and next history stays valid`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("loop", cityArgs()),
            FakeStep.toolCall("loop", cityArgs()),
            FakeStep.reply("next answer"),
        )
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            maxSteps = 2
            tools {
                readTool<HistoryCityInput>("loop", "Loops") { "again" }
            }
        }
        assertFailsWith<MaxStepsExceededException> {
            agent.invoke("go", conversationId = "c1")
        }
        assertEquals(emptyList(), checkpointer.load("c1"))
        assertEquals("next answer", agent.invoke("again", conversationId = "c1").text)
        assertProtocolValid(model.requests.last().messages)
        assertProtocolValid(checkpointer.load("c1"))
    }

    @Test
    fun `provider error mid-turn saves nothing and next history stays valid`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", cityArgs()),
            FakeStep.error(ProviderException(503, "provider down")),
            FakeStep.reply("next answer"),
        )
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            maxRetries = 0
            tools {
                readTool<HistoryCityInput>("lookup", "Looks up") { "sunny" }
            }
        }
        assertFailsWith<ProviderException> { agent.invoke("go", conversationId = "c1") }
        assertEquals(emptyList(), checkpointer.load("c1"))
        assertEquals("next answer", agent.invoke("again", conversationId = "c1").text)
        assertEquals(
            listOf("again"),
            model.requests.last().messages.filterIsInstance<Message.User>().map { it.text },
        )
        assertProtocolValid(model.requests.last().messages)
    }
}
