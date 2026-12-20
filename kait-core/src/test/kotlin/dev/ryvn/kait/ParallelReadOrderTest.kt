package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class ReadOrderInput(val item: String)

class ParallelReadOrderTest {

    private fun oneStep(items: List<String>): FakeModel {
        var turn = 0
        return FakeModel {
            turn++
            if (turn == 1) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        items.mapIndexed { index, item ->
                            ToolCall("call_$index", "lookup", buildJsonObject { put("item", item) })
                        },
                    ),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
            }
        }
    }

    @Test
    fun `parallel read results keep request order when completion is reversed`() = runTest {
        val completed = mutableListOf<String>()
        val delays = mapOf("first" to 300L, "second" to 200L, "third" to 100L)
        val model = oneStep(listOf("first", "second", "third"))
        val agent = createAgent {
            this.model = model
            tools {
                readTool<ReadOrderInput>("lookup", "Lookup") { input ->
                    delay(delays.getValue(input.item))
                    completed += input.item
                    "result-${input.item}"
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals("done", result.text)
        assertEquals(listOf("third", "second", "first"), completed)
        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("call_0", "call_1", "call_2"), outputs.map { it.toolCallId })
        assertEquals(
            listOf("result-first", "result-second", "result-third"),
            outputs.map { it.text },
        )
    }

    @Test
    fun `parallel read error keeps its request position among successes`() = runTest {
        val model = oneStep(listOf("slow-ok", "fast-fail", "mid-ok"))
        val delays = mapOf("slow-ok" to 300L, "fast-fail" to 50L, "mid-ok" to 150L)
        val agent = createAgent {
            this.model = model
            tools {
                readTool<ReadOrderInput>("lookup", "Lookup") { input ->
                    delay(delays.getValue(input.item))
                    if (input.item == "fast-fail") throw IllegalStateException("lookup down")
                    "result-${input.item}"
                }
            }
        }
        agent.invoke("go")
        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("call_0", "call_1", "call_2"), outputs.map { it.toolCallId })
        assertEquals(listOf(false, true, false), outputs.map { it.isError })
        assertEquals("result-slow-ok", outputs[0].text)
        assertEquals("result-mid-ok", outputs[2].text)
    }
}
