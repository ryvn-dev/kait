package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class ContractInput(val city: String)

class ContractTest {
    @Test
    fun `transition table truncated tool call never executes`() = runTest {
        var executions = 0
        val fake = FakeModel.ofSteps(
            FakeStep.ToolCallStep(
                name = "get_weather",
                finishReason = FinishReason.Length,
            ),
            FakeStep.reply("recovered"),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<ContractInput>("get_weather", "Get weather") {
                    executions++
                    "sunny"
                }
            }
        }
        val result = agent.invoke("weather?")
        assertEquals(0, executions)
        assertEquals("recovered", result.text)
    }

    @Test
    fun `streaming rules ids pair and slow collector loses nothing`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "get_weather", id = "call_a"),
            FakeStep.replyChunks("a", "b", "c"),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<ContractInput>("get_weather", "Get weather") { "sunny" }
            }
        }
        val events = mutableListOf<AgentEvent>()
        agent.stream("weather?").collect { event ->
            delay(10)
            events += event
        }
        val started = events.filterIsInstance<AgentEvent.ToolStarted>().single()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("call_a", started.id)
        assertEquals(started.id, finished.id)
        assertTrue(events.last() is AgentEvent.Completed)
        assertEquals(1, events.count { it is AgentEvent.Completed })
        assertEquals(
            listOf("a", "b", "c"),
            events.filterIsInstance<AgentEvent.Token>().map { it.text },
        )
    }

    @Test
    fun `hook authority afterModel removal fails closed`() = runTest {
        var executions = 0
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather"),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<ContractInput>("get_weather", "Get weather") {
                    executions++
                    "sunny"
                }
            }
            middleware {
                afterModel { state ->
                    val messages = state.messages.map { message ->
                        if (message is Message.Assistant) {
                            message.copy(text = "blocked", toolCalls = emptyList())
                        } else {
                            message
                        }
                    }
                    state.withMessages(messages)
                }
            }
        }
        assertEquals("blocked", agent.invoke("weather?").text)
        assertEquals(0, executions)
    }

    @Test
    fun `run scope exposes idempotency key and counts attempts`() = runTest {
        val keys = mutableListOf<String>()
        var seenRunId = ""
        val fake = FakeModel.ofSteps(
            FakeStep.error(ProviderException(500, "boom")),
            FakeStep.toolCall("get_weather"),
            FakeStep.reply("done"),
        )
        val agent = createAgent {
            model = fake
            maxRetries = 1
            tools {
                readTool<ContractInput>("get_weather", "Get weather") { "sunny" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    keys += request.idempotencyKey
                    seenRunId = currentCoroutineContext()[KaitRun]?.runId ?: ""
                    handler(request)
                }
            }
        }
        val result = agent.invoke("weather?")
        assertTrue(result.runId.isNotBlank())
        assertEquals(result.runId, seenRunId)
        assertEquals(listOf("${result.runId}:0:0"), keys)
        assertEquals(3, result.providerAttempts)
    }

    @Test
    fun `provider attempt cap is separate from steps`() = runTest {
        val fake = FakeModel.ofSteps(
            FakeStep.error(ProviderException(500, "boom")),
            FakeStep.error(ProviderException(500, "boom")),
            FakeStep.reply("never"),
        )
        val agent = createAgent {
            model = fake
            maxRetries = 5
            maxProviderAttempts = 2
        }
        assertFailsWith<LimitExceededException> { agent.invoke("hi") }
    }
}
