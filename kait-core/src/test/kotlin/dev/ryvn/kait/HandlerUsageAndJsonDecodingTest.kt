package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class PingInput(val value: String = "")

@Serializable
data class DecodedSentiment(val label: String, val score: Double)

class HandlerUsageAndJsonDecodingTest {
    @Test
    fun secondHandlerCallFailsAndToolRunsOnce() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("ping"), FakeStep.reply("done")))
            maxRetries = 0
            tools {
                readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    val first = handler(request)
                    handler(request)
                    first
                }
            }
        }
        val error = assertFailsWith<KaitException> { agent.invoke("go") }
        assertEquals(1, runs.get())
        assertEquals("KAIT-E120", error.code)
    }

    @Test
    fun hookCannotLowerUsage() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello")
            maxRetries = 0
            middleware {
                afterModel { state -> AgentState(state.messages) }
            }
        }
        val result = agent.invoke("go")
        assertEquals(Usage(10, 5), result.usage)
    }

    @Test
    fun hookMayAddUsage() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello")
            maxRetries = 0
            middleware {
                afterModel { state -> state.withUsage(state.usage + Usage(100, 0)) }
            }
        }
        assertEquals(Usage(110, 5), agent.invoke("go").usage)
    }

    @Test
    fun hiddenToolIsRejectedAtGate() = runTest {
        val runs = AtomicInteger(0)
        val rejected = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel(
                listOf(FakeStep.toolCall("delete"), FakeStep.reply("done")),
            )
            maxRetries = 0
            tools {
                readTool<PingInput>("delete", "Delete") { _, _ ->
                    runs.incrementAndGet(); "deleted"
                }
            }
            middleware {
                use(object : AgentMiddleware<Unit> {
                    override suspend fun wrapModelCall(
                        request: ModelRequest,
                        context: Unit,
                        handler: suspend (ModelRequest) -> ModelResponse,
                    ): ModelResponse =
                        handler(request.withTools(request.tools.filter { it.name != "delete" }))

                    override suspend fun onToolRejected(
                        request: ToolCallRequest,
                        error: KaitException,
                        context: Unit,
                    ) {
                        rejected += request.name
                    }
                })
            }
        }
        val events = mutableListOf<AgentEvent>()
        agent.stream("go").collect { events += it }
        assertEquals(0, runs.get())
        assertEquals(listOf("delete"), rejected)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
    }

    @Test
    fun proseWrappedJsonDecodes() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted(
                "Here is the result: {\"label\":\"positive\",\"score\":0.9} Hope that helps!",
            )
            maxRetries = 0
        }
        assertEquals(0.9, agent.invoke<DecodedSentiment>("Classify").score)
    }

    @Test
    fun fencedJsonWithProseDecodes() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted(
                "Result:\n```json\n{\"label\":\"positive\",\"score\":0.9}\n```\nDone.",
            )
            maxRetries = 0
        }
        assertEquals("positive", agent.invoke<DecodedSentiment>("Classify").label)
    }

    @Test
    fun lenientJsonIsSyntaxFailureAndRepaired() = runTest {
        val model = FakeModel.scripted(
            "{label:'positive',score:0.9}",
            "{\"label\":\"positive\",\"score\":0.9}",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        assertEquals(0.9, agent.invoke<DecodedSentiment>("Classify").score)
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("not valid JSON" in repair, repair)
    }

    @Test
    fun noJsonRepairMessageDiffers() = runTest {
        val model = FakeModel.scripted(
            "I cannot tell.",
            "{\"label\":\"positive\",\"score\":0.9}",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        agent.invoke<DecodedSentiment>("Classify")
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("no JSON object" in repair, repair)
    }

    @Test
    fun schemaRepairMessageDiffers() = runTest {
        val model = FakeModel.scripted(
            "{\"label\":\"positive\"}",
            "{\"label\":\"positive\",\"score\":0.9}",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        agent.invoke<DecodedSentiment>("Classify")
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("schema" in repair, repair)
    }

    @Test
    fun truncatedStructuredOutputRepairs() = runTest {
        val model = FakeModel(
            listOf(
                FakeStep.Reply(
                    "{\"label\":\"positive\",\"sco",
                    finishReason = FinishReason.Length,
                ),
                FakeStep.Reply("{\"label\":\"positive\",\"score\":0.9}"),
            ),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        assertEquals(0.9, agent.invoke<DecodedSentiment>("Classify").score)
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("truncated" in repair, repair)
    }

    @Test
    fun builtInRetryIsInnermost() = runTest {
        val providerCalls = AtomicInteger(0)
        val entries = AtomicInteger(0)
        val model = FakeModel {
            if (providerCalls.incrementAndGet() < 3) {
                throw ProviderException(503, "provider unavailable")
            }
            ModelResponse(Message.Assistant("ok"), Usage(1, 1))
        }
        val agent = createAgent {
            this.model = model
            maxRetries = 2
            middleware {
                repeat(3) {
                    wrapModelCall { request, handler ->
                        entries.incrementAndGet()
                        handler(request)
                    }
                }
            }
        }
        assertEquals("ok", agent.invoke("go").text)
        assertEquals(3, providerCalls.get())
        assertEquals(3, entries.get())
    }
}
