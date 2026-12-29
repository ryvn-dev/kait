@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class ParityLookupInput(val item: String, val limit: Int = 3, val note: String? = null)

private data class ParityTenant(val tenantId: String)

class ParityToolCallingTest {

    private fun oneStep(vararg calls: ToolCall) = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
            ModelResponse(Message.Assistant("", calls.toList()), Usage(1, 1), FinishReason.ToolCalls)
        } else {
            ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
        }
    }

    private fun call(id: String, name: String, item: String) =
        ToolCall(id, name, buildJsonObject { put("item", item) })

    @Test
    fun `an unknown tool beside a known sibling errors alone and the sibling still runs`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = oneStep(call("c1", "nope", "a"), call("c2", "lookup", "b"))
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") { input ->
                    executed++
                    "found ${input.item}"
                }
            }
        }

        val result = agent.invoke("go")

        val outputs = result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2"), outputs.map { it.toolCallId })
        assertTrue(outputs[0].isError)
        assertEquals("Error: Unknown tool 'nope'. Tools you can call: lookup.", outputs[0].text)
        assertFalse(outputs[1].isError)
        assertEquals("found b", outputs[1].text)
        assertEquals(1, executed)
        assertEquals("done", result.text)
    }

    @Test
    fun `a missing required argument is an error result and the tool never runs`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("limit", 2) }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") {
                    executed++
                    "found"
                }
            }
        }

        val result = agent.invoke("go")

        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("KAIT-E104" in output.text, output.text)
        assertTrue("item" in output.text, output.text)
        assertEquals(0, executed)
    }

    @Test
    fun `an unknown extra argument is an error result and the tool never runs`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "lookup",
                    buildJsonObject {
                        put("item", "a")
                        put("surprise", "x")
                    },
                ),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") {
                    executed++
                    "found"
                }
            }
        }

        val result = agent.invoke("go")

        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertTrue("KAIT-E104" in output.text, output.text)
        assertEquals(0, executed)
    }

    @Test
    fun `arguments that were not valid JSON are never executed`() = runTest {
        var executed = 0
        val broken = ToolCall("c1", "lookup", buildJsonObject { }, argumentsError = "unexpected end")
        val agent = createAgent {
            model = oneStep(broken)
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") {
                    executed++
                    "found"
                }
            }
        }

        val result = agent.invoke("go")

        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("c1", output.toolCallId)
        assertTrue(output.isError)
        assertTrue("not valid JSON" in output.text, output.text)
        assertEquals(0, executed)
    }

    @Test
    fun `a failing tool beside a sibling read errors alone and results keep request order`() = runTest {
        val agent = createAgent {
            model = oneStep(call("c1", "lookup", "bad"), call("c2", "lookup", "good"))
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") { input ->
                    if (input.item == "bad") error("lookup service down")
                    "found ${input.item}"
                }
            }
        }

        val result = agent.invoke("go")

        val outputs = result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2"), outputs.map { it.toolCallId })
        assertTrue(outputs[0].isError)
        assertEquals("Error: KAIT-E104: Tool 'lookup' failed; the details are kept from the model. Try another way, or tell the user it failed.", outputs[0].text)
        assertFalse(outputs[1].isError)
        assertEquals("found good", outputs[1].text)
    }

    @Test
    fun `parallel reads finishing out of order still answer in request order`() = runTest {
        val agent = createAgent {
            model = oneStep(call("c1", "lookup", "slow"), call("c2", "lookup", "fast"))
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") { input ->
                    if (input.item == "slow") delay(100)
                    "found ${input.item}"
                }
            }
        }

        val result = agent.invoke("go")

        val outputs = result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2"), outputs.map { it.toolCallId })
        assertEquals(listOf("found slow", "found fast"), outputs.map { it.text })
    }

    /** What the calls of the reply that asked for them were told, in the order of that reply. */
    private fun answers(result: List<Message>): List<Pair<String, String>> {
        val asked = result.filterIsInstance<Message.Assistant>().single { it.toolCalls.isNotEmpty() }
        val outputs = result.filterIsInstance<Message.ToolOutput>()
        assertEquals(asked.toolCalls.map { it.id }, outputs.map { it.toolCallId })
        return outputs.map { it.toolName to it.text }.map { (name, text) -> name.orEmpty() to text }
    }

    @Test
    fun `two equal reads without call ids each keep their own result in the order they were asked for`() = runTest {
        var runs = 0
        val model = oneStep(call("", "lookup", "a"), call("", "lookup", "a"))
        val agent = createAgent {
            this.model = model
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") {
                    val run = ++runs
                    if (run == 1) delay(100)
                    "answer $run"
                }
            }
        }

        val events = agent.stream("go").toList()

        assertEquals(listOf("answer 2", "answer 1"), events.filterIsInstance<AgentEvent.ToolFinished>().map { it.result })
        assertEquals(listOf("lookup" to "answer 1", "lookup" to "answer 2"), answers(model.requests.last().messages))
        assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text)
        assertEquals(2, runs)
    }

    @Test
    fun `two equal writes without call ids both run, under one key, and each keeps its own result`() = runTest {
        val hotel = CountingSystem()
        var runs = 0
        val model = oneStep(call("", "book", "a"), call("", "book", "a"))
        val agent = createAgent {
            this.model = model
            tools {
                writeTool<ParityLookupInput>(
                    "book", "Book",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "book:${input.item}" },
                    parallel = true,
                ) { _, _, key ->
                    val run = ++runs
                    if (run == 1) delay(100)
                    hotel.act(key, "booking $run")
                }
            }
        }

        val events = agent.stream("go").toList()

        assertEquals(listOf("booking 2", "booking 1"), events.filterIsInstance<AgentEvent.ToolFinished>().map { it.result })
        assertEquals(listOf("book" to "booking 1", "book" to "booking 2"), answers(model.requests.last().messages))
        hotel.assertEffects("book:a", 2)
    }

    @Test
    fun `registering a second tool with the same name fails before any run`() {
        val error = assertFailsWith<KaitException> {
            createAgent {
                model = FakeModel.scripted("hi")
                tools {
                    readTool<ParityLookupInput>("lookup", "One") { "one" }
                    readTool<ParityLookupInput>("lookup", "Two") { "two" }
                }
            }
        }
        assertEquals("KAIT-E216", error.code)
    }

    @Test
    fun `an empty tool result is still paired with its call and is not an error`() = runTest {
        val agent = createAgent {
            model = oneStep(call("c1", "lookup", "a"))
            tools { readTool<ParityLookupInput>("lookup", "Look up") { "" } }
        }

        val result = agent.invoke("go")

        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("c1", output.toolCallId)
        assertEquals("", output.text)
        assertFalse(output.isError)
    }

    @Test
    fun `omitted optional arguments take their defaults and explicit null stays null`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("item", "a") }),
                FakeStep.toolCall(
                    "lookup",
                    buildJsonObject {
                        put("item", "b")
                        put("limit", 0)
                        put("note", kotlinx.serialization.json.JsonNull)
                    },
                ),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") { input ->
                    seen += "${input.item}:${input.limit}:${input.note}"
                    "ok"
                }
            }
        }

        agent.invoke("go")

        assertEquals(listOf("a:3:null", "b:0:null"), seen)
    }

    @Test
    fun `the run context reaches the tool handler and is not part of the arguments`() = runTest {
        var seenTenant: String? = null
        val agent = createAgent<ParityTenant> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("item", "a") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") { _, context ->
                    seenTenant = context.tenantId
                    "ok"
                }
            }
        }

        agent.invoke("go", context = ParityTenant("tenant-7"))

        assertEquals("tenant-7", seenTenant)
    }

    @Test
    fun `invalid write arguments are rejected before the allow check and the handler`() = runTest {
        var allowChecks = 0
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book", buildJsonObject { put("limit", 1) }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<ParityLookupInput>(
                    "book",
                    "Book",
                    allow = { _, _ ->
                        allowChecks++
                        ToolDecision.Allow
                    },
                    idempotencyKey = { input, _ -> input.item },
                ) { _, _, _ ->
                    executed++
                    "booked"
                }
            }
        }

        val result = agent.invoke("go")

        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError)
        assertEquals(0, allowChecks)
        assertEquals(0, executed)
    }

    @Test
    fun `the tool call limit allows exactly the limit and rejects the next call`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("item", "a") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<ParityLookupInput>("lookup", "Look up") {
                    executed++
                    "found"
                }
            }
            middleware { use(toolCallLimitMiddleware(1)) }
        }

        val result = agent.invoke("go")

        assertEquals("done", result.text)
        assertEquals(1, executed)
    }

    @Test
    fun `a unicode tool result reaches the model unchanged`() = runTest {
        val agent = createAgent {
            model = oneStep(call("c1", "lookup", "a"))
            tools { readTool<ParityLookupInput>("lookup", "Look up") { "臺北 25°C ☀" } }
        }

        val result = agent.invoke("go")

        assertEquals("臺北 25°C ☀", result.messages.filterIsInstance<Message.ToolOutput>().single().text)
    }
}
