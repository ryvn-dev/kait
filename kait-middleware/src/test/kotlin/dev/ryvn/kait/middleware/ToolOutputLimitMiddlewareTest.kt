package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.TextContentPart
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ToolOutputLimitMiddlewareTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun lookupThenReply(): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_1"),
        FakeStep.reply("Done."),
    )

    private fun lastToolResult(model: FakeModel): Message.ToolOutput =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    private fun truncated(kept: String, original: Int, tool: String = "lookup"): String =
        kept + "\n\n[This output is not whole: the tool returned $original characters and only the first ${kept.length} " +
            "are shown, so its end is missing. Before you answer, call '$tool' again yourself with arguments that return less.]"

    private fun truncatedError(kept: String, original: Int): String =
        kept + "\n\n[Output truncated: the tool returned $original characters and only the first ${kept.length} " +
            "are shown. Narrow the request to see the rest.]"

    @Test
    fun `output within the limit is returned unchanged`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "x".repeat(10) } }
            middleware { use(toolOutputLimitMiddleware(10)) }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(Message.ToolOutput("call_1", "x".repeat(10), isError = false, toolName = "lookup"), lastToolResult(model))
    }

    @Test
    fun `oversized output is truncated with a notice the model sees`() = runTest {
        val model = lookupThenReply()
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    runs++
                    "0123456789".repeat(5)
                }
            }
            middleware { use(toolOutputLimitMiddleware(12)) }
        }
        agent.invoke("go")
        assertEquals(1, runs)
        assertEquals(
            Message.ToolOutput("call_1", truncated("012345678901", 50), isError = false, toolName = "lookup"),
            lastToolResult(model),
        )
    }

    @Test
    fun `Truncate is the default overflow behaviour`() = runTest {
        val defaulted = lookupThenReply()
        val explicit = lookupThenReply()
        for ((model, limit) in listOf(
            defaulted to toolOutputLimitMiddleware<Unit>(12),
            explicit to toolOutputLimitMiddleware<Unit>(12, onOverflow = ToolOutputOverflow.Truncate),
        )) {
            createAgent {
                this.model = model
                tools { readTool<CityInput>("lookup", "Lookup") { "0123456789".repeat(5) } }
                middleware { use(limit) }
            }.invoke("go")
        }
        assertEquals(lastToolResult(explicit), lastToolResult(defaulted))
        assertEquals(truncated("012345678901", 50), lastToolResult(defaulted).text)
    }

    @Test
    fun `truncation does not split a surrogate pair`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "ab😀cdef" } }
            middleware { use(toolOutputLimitMiddleware(3)) }
        }
        agent.invoke("go")
        assertEquals(truncated("ab", 8), lastToolResult(model).text)
    }

    @Test
    fun `perTool overrides the default limit`() = runTest {
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(ToolCall("call_big", "big", city), ToolCall("call_small", "small", city)),
                    ),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Done."), Usage(1, 1))
            }
        }
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("big", "Big") { "b".repeat(20) }
                readTool<CityInput>("small", "Small") { "s".repeat(20) }
            }
            middleware { use(toolOutputLimitMiddleware(5, perTool = mapOf("big" to 50))) }
        }
        agent.invoke("go")
        assertEquals(
            listOf(
                Message.ToolOutput("call_big", "b".repeat(20), isError = false, toolName = "big"),
                Message.ToolOutput("call_small", truncated("sssss", 20, "small"), isError = false, toolName = "small"),
            ),
            model.requests.last().messages.filterIsInstance<Message.ToolOutput>(),
        )
    }

    @Test
    fun `ERROR_RESULT replaces oversized output with an error the model sees`() = runTest {
        val model = lookupThenReply()
        var runs = 0
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    runs++
                    "x".repeat(100)
                }
            }
            middleware { use(toolOutputLimitMiddleware(40, onOverflow = ToolOutputOverflow.ErrorResult)) }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(1, runs)
        assertEquals(
            Message.ToolOutput(
                "call_1",
                "Error: tool 'lookup' returned 100 characters, over the limit of 40. " +
                    "Call it again yourself with arguments that make it return less, such as a smaller range: the same request returns too much again.",
                isError = true,
                toolName = "lookup",
            ),
            lastToolResult(model),
        )
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `an oversized read in error mode gives the model the error alone and the application its artifacts`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput, ToolContent>("lookup", "Lookup") { input ->
                    ToolContent("x".repeat(100)).withParts(listOf(TextContentPart("more"))).withArtifact("rows", 7).withNext("lookup", input)
                }
            }
            middleware { use(toolOutputLimitMiddleware(40, onOverflow = ToolOutputOverflow.ErrorResult)) }
        }

        val call = agent.invoke("go").toolCalls.single()

        val error = "Error: tool 'lookup' returned 100 characters, over the limit of 40. Call it again yourself with arguments that make it return less, such as a smaller range: the same request returns too much again."
        assertEquals(Message.ToolOutput("call_1", error, isError = true, toolName = "lookup"), lastToolResult(model))
        assertEquals(ToolCallOutcome.Failed, call.outcome)
        assertEquals(7, call.content?.artifact<Int>("rows"))
    }

    @Test
    fun `error results within the limit pass through untouched`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { throw ToolException("lookup", "boom") } }
            middleware { use(toolOutputLimitMiddleware(40, onOverflow = ToolOutputOverflow.ErrorResult)) }
        }
        agent.invoke("go")
        assertEquals(Message.ToolOutput("call_1", "Error: KAIT-E104: boom", isError = true, toolName = "lookup"), lastToolResult(model))
    }

    @Test
    fun `oversized error results are truncated and stay errors in both modes`() = runTest {
        for (mode in ToolOutputOverflow.entries) {
            val model = lookupThenReply()
            val agent = createAgent {
                this.model = model
                tools { readTool<CityInput>("lookup", "Lookup") { throw ToolException("lookup", "e".repeat(30)) } }
                middleware { use(toolOutputLimitMiddleware(10, onOverflow = mode)) }
            }
            agent.invoke("go")
            assertEquals(
                Message.ToolOutput("call_1", truncatedError("Error: KAI", 48), isError = true, toolName = "lookup"),
                lastToolResult(model),
            )
        }
    }

    @Test
    fun `tool failure with throwOnToolError propagates unchanged`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            throwOnToolError = true
            tools { readTool<CityInput>("lookup", "Lookup") { error("e".repeat(100)) } }
            middleware { use(toolOutputLimitMiddleware(10, onOverflow = ToolOutputOverflow.ErrorResult)) }
        }
        val error = assertFailsWith<ToolException> { agent.invoke("go") }
        assertEquals("lookup", error.toolName)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `run cancellation during a tool propagates`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(10_000)
                    "x".repeat(100)
                }
            }
            middleware { use(toolOutputLimitMiddleware(10)) }
        }
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
            try {
                agent.invoke("go")
            } catch (e: Throwable) {
                failure.complete(e)
                throw e
            }
        }
        delay(1_000)
        job.cancelAndJoin()
        assertIs<CancellationException>(failure.await())
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `two concurrent runs are limited independently`() = runTest {
        val model = FakeModel { request ->
            delay(100)
            val task = request.messages.filterIsInstance<Message.User>().last().text
            val toolResult = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (toolResult == null) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_$task", "echo", buildJsonObject { put("city", task) }))),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant(toolResult.text), Usage(1, 1))
            }
        }
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("echo", "Echo") { input ->
                    delay(100)
                    input.city
                }
            }
            middleware { use(toolOutputLimitMiddleware(5)) }
        }
        val long = async { agent.invoke("abcdefghij") }
        val short = async { agent.invoke("abc") }
        assertEquals("abc", short.await().text)
        assertEquals(truncated("abcde", 10, "echo"), long.await().text)
    }

    @Test
    fun `stream emits ToolFinished with the truncated output`() = runTest {
        val agent = createAgent {
            model = lookupThenReply()
            tools { readTool<CityInput>("lookup", "Lookup") { "x".repeat(20) } }
            middleware { use(toolOutputLimitMiddleware(4)) }
        }
        val events = agent.stream("go").toList()
        assertTrue(AgentEvent.ToolFinished("call_1", "lookup", truncated("xxxx", 20), isError = false) in events)
        assertIs<AgentEvent.Completed>(events.last())
    }

    private fun payAgainAfterAnError(): FakeModel = FakeModel { request ->
        val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
        if (outputs.isEmpty() || (outputs.last().isError && outputs.size < 2)) {
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("call_${outputs.size}", "pay", city))),
                Usage(1, 1),
                FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("Done."), Usage(1, 1))
        }
    }

    @Test
    fun `an over-limit completed write stays successful and never invites a second write`() = runTest {
        for (mode in ToolOutputOverflow.entries) {
            val model = payAgainAfterAnError()
            val keys = mutableListOf<String>()
            val agent = createAgent {
                this.model = model
                tools {
                    writeTool<CityInput>(
                        "pay", "Pay",
                        allow = { _, _ -> ToolDecision.Allow },
                        repeat = WriteRepeat.NewWrite,
                    ) { _, _, key ->
                        keys += key
                        "paid; receipt " + "x".repeat(500)
                    }
                }
                middleware { use(toolOutputLimitMiddleware(100, onOverflow = mode)) }
            }
            val events = agent.stream("pay").toList()
            val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
            val seen = model.requests[1].messages.filterIsInstance<Message.ToolOutput>().single()
            assertEquals(1, keys.size, "$mode ran the completed write again")
            assertEquals(listOf(ToolCallOutcome.Completed), finished.map { it.outcome }, "$mode")
            assertEquals(listOf(false), finished.map { it.isError }, "$mode")
            assertEquals(false, seen.isError, "$mode")
            assertTrue("completed" in seen.text && "514 characters" in seen.text, "$mode: ${seen.text}")
            assertTrue("Do not call it again" in seen.text, "$mode: ${seen.text}")
            assertTrue("narrower" !in seen.text && "Narrow" !in seen.text, "$mode: ${seen.text}")
        }
    }

    @Test
    fun `an over-limit write error keeps its outcome and does not ask for a narrower request`() = runTest {
        val model = lookupThenReply()
        val events = createAgent {
            this.model = model
            tools {
                writeTool<CityInput>(
                    "lookup", "Book",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "book:${input.city}" },
                ) { _, _, _ -> error("connection reset " + "e".repeat(300)) }
            }
            middleware { use(toolOutputLimitMiddleware(150, onOverflow = ToolOutputOverflow.ErrorResult)) }
        }.stream("go").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertTrue(finished.isError)
        val seen = lastToolResult(model)
        assertTrue(seen.isError)
        assertTrue(seen.text.startsWith("Error: KAIT-E123: Tool 'lookup' outcome is unknown for intent 'book:A'"), seen.text)
        assertTrue("[Output truncated:" in seen.text && "Narrow" !in seen.text, seen.text)
    }

    @Test
    fun `read and write over the limit side by side keep their own model-visible text in both modes`() = runTest {
        for (mode in ToolOutputOverflow.entries) {
            val model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) {
                    ModelResponse(
                        Message.Assistant(
                            "",
                            listOf(
                                ToolCall("call_read", "lookup", city),
                                ToolCall("call_write", "pay", city),
                            ),
                        ),
                        Usage(1, 1),
                        FinishReason.ToolCalls,
                    )
                } else {
                    ModelResponse(Message.Assistant("Done."), Usage(1, 1))
                }
            }
            var writes = 0
            val events = createAgent {
                this.model = model
                tools {
                    readTool<CityInput>("lookup", "Lookup") { "r".repeat(30) }
                    writeTool<CityInput>(
                        "pay", "Pay",
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { input, _ -> "pay:${input.city}" },
                    ) { _, _, _ ->
                        writes++
                        "p".repeat(30)
                    }
                }
                middleware { use(toolOutputLimitMiddleware(10, onOverflow = mode)) }
            }.stream("go").toList()

            val readText = if (mode == ToolOutputOverflow.Truncate) {
                truncated("r".repeat(10), 30)
            } else {
                "Error: tool 'lookup' returned 30 characters, over the limit of 10. " +
                    "Call it again yourself with arguments that make it return less, such as a smaller range: the same request returns too much again."
            }
            val writeText = if (mode == ToolOutputOverflow.Truncate) {
                "p".repeat(10) + "\n\n[Output truncated: the write completed; its output has 30 characters " +
                    "and only the first 10 are shown. Do not call it again to see the rest.]"
            } else {
                "Tool 'pay' completed its write, but its output of 30 characters is over the " +
                    "limit of 10 and is not shown. Do not call it again to see the output."
            }
            assertEquals(
                listOf(
                    Message.ToolOutput("call_read", readText, isError = mode == ToolOutputOverflow.ErrorResult, toolName = "lookup"),
                    Message.ToolOutput("call_write", writeText, isError = false, toolName = "pay"),
                ),
                model.requests.last().messages.filterIsInstance<Message.ToolOutput>(),
                "$mode",
            )
            val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
            assertEquals(listOf("lookup", "pay"), finished.map { it.name }, "$mode")
            assertEquals(
                listOf(
                    if (mode == ToolOutputOverflow.ErrorResult) ToolCallOutcome.Failed else ToolCallOutcome.Completed,
                    ToolCallOutcome.Completed,
                ),
                finished.map { it.outcome },
                "$mode",
            )
            assertEquals(1, writes, "$mode")
        }
    }

    @Test
    fun `construction fails for non-positive limits`() {
        assertFailsWith<IllegalArgumentException> { toolOutputLimitMiddleware<Unit>(0) }
        assertFailsWith<IllegalArgumentException> { toolOutputLimitMiddleware<Unit>(-5) }
        val error = assertFailsWith<IllegalArgumentException> {
            toolOutputLimitMiddleware<Unit>(10, perTool = mapOf("lookup" to 0))
        }
        assertTrue("lookup" in error.message!!)
    }
}
