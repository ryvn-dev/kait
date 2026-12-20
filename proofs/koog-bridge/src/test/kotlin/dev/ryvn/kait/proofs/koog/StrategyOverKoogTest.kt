@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.prompt.message.MessagePart
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentEventStamper
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.RepeatIsNewWrite
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.Usage
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A strategy written against the ports alone: ask, run each requested tool, ask again, and stamp every event. */
suspend fun answerWithTools(model: ModelPort, tools: ToolPort, prompt: String, runId: String, maxSteps: Int = 4): List<AgentEvent> {
    val stamper = AgentEventStamper(runId)
    val events = mutableListOf<AgentEvent>()
    val conversation = mutableListOf<Message>(Message.User(prompt))
    var usage = Usage()
    repeat(maxSteps) { step ->
        val response = model.complete(ModelPortRequest(conversation.toList()).withTools(tools.tools))
        usage += response.usage ?: Usage()
        conversation += response.message
        if (response.message.toolCalls.isEmpty()) {
            events += stamper.stamp(AgentEvent.Completed(response.message.text, usage, response.finishReason))
            return events
        }
        for ((index, call) in response.message.toolCalls.withIndex()) {
            events += stamper.stamp(AgentEvent.ToolStarted(call.id, call.name, call.arguments))
            val result = tools.call(call, step, index)
            events += stamper.stamp(AgentEvent.ToolFinished(call.id, call.name, result.text, result.isError, result.outcome))
            conversation += Message.ToolOutput(call.id, result.text, result.isError, toolName = call.name)
        }
    }
    error("No answer after $maxSteps model calls.")
}

class StrategyOverKoogTest {
    @Test
    fun aStrategyRunsEndToEndOnKoogThroughKaitPorts() = runTest {
        val weather = weatherTool()
        val book = bookTool()
        val tools = koogToolPort(Unit, runId = "run-1") {
            read(weather)
            write(book, allow = { _, _ -> ToolDecision.Deny("booking is closed") }, idempotencyKey = RepeatIsNewWrite)
        }
        val executor = ScriptedPromptExecutor(
            reply(
                MessagePart.Tool.Call("call-1", "weather", """{"city":"Taipei"}"""),
                MessagePart.Tool.Call("call-2", "book", """{"flight":"BR198","seats":1}"""),
                finishReason = "tool_calls",
                inputTokens = 30,
                outputTokens = 12,
            ),
            reply(MessagePart.Text("Sunny in Taipei; booking is closed."), finishReason = "stop", inputTokens = 55, outputTokens = 9),
        )
        val model = KoogModelPort(executor, testModel)

        val events = answerWithTools(model, tools, "Weather in Taipei, and book BR198?", runId = "run-1")

        assertEquals((0L until 5L).toList(), events.map { it.sequence })
        assertTrue(events.all { it.runId == "run-1" })
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected), finished.map { it.outcome })
        assertEquals("sunny in Taipei", finished.first().result)
        assertTrue(book.calls.isEmpty())
        val completed = events.last() as AgentEvent.Completed
        assertEquals("Sunny in Taipei; booking is closed.", completed.text)
        assertEquals(Usage(85, 21), completed.usage)
        assertEquals(FinishReason.Stop, completed.finishReason)
        assertEquals(listOf("weather", "book"), executor.calls.first().tools.map { it.name })
        assertEquals(
            listOf(
                MessagePart.Tool.Result("call-1", "weather", "sunny in Taipei", isError = false),
                MessagePart.Tool.Result("call-2", "book", "Error: tool call denied: booking is closed", isError = true),
            ),
            executor.calls.last().prompt.messages.takeLast(2).map { it.parts.single() },
        )
        assertEquals(0, executor.streamingCalls)
    }

    @Test
    fun theDefaultRuntimeIsNotOnTheClasspath() {
        assertFailsWith<ClassNotFoundException> { Class.forName("dev.ryvn.kait.core.KaitRuntime") }
    }
}
