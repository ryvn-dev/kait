package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ToolTimeoutMiddlewareTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun lookupThenReply(): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_1"),
        FakeStep.reply("Done."),
    )

    private fun lastToolResult(model: FakeModel): Message.ToolOutput =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()

    @Test
    fun `fast tool result is returned unchanged`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { input -> "pong-${input.city}" } }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        agent.invoke("go")
        assertEquals(Message.ToolOutput("call_1", "pong-A", isError = false, toolName = "lookup"), lastToolResult(model))
    }

    @Test
    fun `an infinite perTool timeout leaves that tool to the run's own timeout`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(60_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds, perTool = mapOf("lookup" to Duration.INFINITE))) }
        }
        agent.invoke("go")
        assertEquals("pong", lastToolResult(model).text)
    }

    @Test
    fun `perTool overrides the default timeout`() = runTest {
        val longer = lookupThenReply()
        val longerAgent = createAgent {
            model = longer
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(2_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds, perTool = mapOf("lookup" to 5.seconds))) }
        }
        longerAgent.invoke("go")
        assertEquals("pong", lastToolResult(longer).text)

        val shorter = lookupThenReply()
        val shorterAgent = createAgent {
            model = shorter
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(2_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(10.seconds, perTool = mapOf("lookup" to 100.milliseconds))) }
        }
        shorterAgent.invoke("go")
        assertEquals("Error: tool 'lookup' timed out after 100ms.", lastToolResult(shorter).text)
    }

    @Test
    fun `slow tool becomes an error result the model sees`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val start = testScheduler.currentTime
        val result = agent.invoke("go")
        assertEquals(1_000, testScheduler.currentTime - start)
        assertEquals("Done.", result.text)
        val toolResult = lastToolResult(model)
        assertTrue(toolResult.isError)
        assertEquals("Error: tool 'lookup' timed out after 1s.", toolResult.text)
    }

    @Test
    fun `a write that returns after the limit ended keeps its result`() = runTest {
        for (behavior in ToolTimeoutBehavior.entries) {
            val model = FakeModel.ofSteps(FakeStep.ToolCallStep(name = "book", arguments = city, id = "call_1"), FakeStep.reply("Done."))
            val agent = createAgent {
                this.model = model
                tools {
                    writeTool<CityInput>("book", "Books a trip", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "book:A" }) { _, _, _ ->
                        withContext(NonCancellable) { delay(2.seconds) }
                        "booked"
                    }
                }
                middleware { use(toolTimeoutMiddleware(1.seconds, onTimeout = behavior)) }
            }

            val events = agent.stream("go").toList()

            val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
            assertEquals(ToolCallOutcome.Completed to "booked", finished.outcome to finished.result, "$behavior")
            assertEquals(Message.ToolOutput("call_1", "booked", isError = false, toolName = "book"), lastToolResult(model), "$behavior")
        }
    }

    @Test
    fun `THROW fails the run with ToolTimeoutException`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds, onTimeout = ToolTimeoutBehavior.Throw)) }
        }
        val error = assertFailsWith<ToolTimeoutException> { agent.invoke("go") }
        assertEquals("lookup", error.toolName)
        assertEquals(1.seconds, error.timeout)
        assertEquals(RunOutcome.ToolFailure, error.outcome)
        assertTrue(error.message!!.contains("perTool"))
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `construction fails for non-positive timeouts`() {
        assertFailsWith<IllegalArgumentException> { toolTimeoutMiddleware<Unit>(0.seconds) }
        assertFailsWith<IllegalArgumentException> {
            toolTimeoutMiddleware<Unit>(1.seconds, perTool = mapOf("lookup" to (-1).seconds))
        }
    }

    @Test
    fun `run cancellation during a tool is not turned into an error result`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(10_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(5.seconds)) }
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
    fun `run timeout during a tool is not turned into an error result`() = runTest {
        val model = lookupThenReply()
        val agent = createAgent {
            this.model = model
            timeout = 2.seconds
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(10_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(5.seconds)) }
        }
        assertFailsWith<KaitTimeoutException> { agent.invoke("go") }
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `one parallel tool timing out does not cancel its sibling`() = runTest {
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        listOf(ToolCall("call_slow", "slow", city), ToolCall("call_fast", "fast", city)),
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
                readTool<CityInput>("slow", "Slow") {
                    delay(5_000)
                    "slow-ok"
                }
                readTool<CityInput>("fast", "Fast") {
                    delay(2_000)
                    "fast-ok"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds, perTool = mapOf("fast" to 3.seconds))) }
        }
        val start = testScheduler.currentTime
        agent.invoke("go")
        assertEquals(2_000, testScheduler.currentTime - start)
        val results = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(
            listOf(
                Message.ToolOutput("call_slow", "Error: tool 'slow' timed out after 1s.", isError = true, toolName = "slow"),
                Message.ToolOutput("call_fast", "fast-ok", isError = false, toolName = "fast"),
            ),
            results,
        )
    }

    @Test
    fun `stream emits ToolFinished for a timed-out tool`() = runTest {
        val agent = createAgent {
            model = lookupThenReply()
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(5_000)
                    "pong"
                }
            }
            middleware { use(toolTimeoutMiddleware(1.seconds)) }
        }
        val events = agent.stream("go").toList()
        assertTrue(
            AgentEvent.ToolFinished("call_1", "lookup", "Error: tool 'lookup' timed out after 1s.", isError = true) in events,
        )
        assertIs<AgentEvent.Completed>(events.last())
    }

    @Test
    fun `a retry wrapper outside the timeout cannot run the tool twice`() = runTest {
        var runs = 0
        val agent = createAgent {
            model = lookupThenReply()
            maxRetries = 0
            tools {
                readTool<CityInput>("lookup", "Lookup") { _ ->
                    runs++
                    delay(10.seconds)
                    "late"
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    val first = handler(request)
                    if (first.isError) handler(request) else first
                }
                use(toolTimeoutMiddleware(1.seconds))
            }
        }
        val error = assertFailsWith<KaitConfigurationException> { agent.invoke("go") }
        assertEquals("KAIT-E120", error.code)
        assertEquals(1, runs)
    }
}
