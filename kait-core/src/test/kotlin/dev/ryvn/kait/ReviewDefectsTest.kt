package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ReviewDefectsTest {

    private fun hideDelete(request: ModelRequest) =
        request.copy(tools = request.tools.filter { it.name != "delete" })

    @Test
    fun aSlowStreamConsumerDoesNotTripModelCallTimeout() = runTest {
        val words = (1..200).map { "w$it " }
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.Reply(words.joinToString(""), chunks = words)))
            timeout = null
            modelCallTimeout = 5.seconds
        }
        val events = mutableListOf<AgentEvent>()
        val failure = runCatching {
            agent.stream("go").collect { delay(100.milliseconds); events += it }
        }.exceptionOrNull()
        assertNull(failure, "stream failed after ${events.size} events: $failure")
        assertEquals(words.joinToString(""), events.filterIsInstance<AgentEvent.Completed>().single().text)
    }


    @Test
    fun aToolHiddenByAnOuterWrapperStaysHiddenWhenAnInnerWrapperAnswers() = runTest {
        val runs = AtomicInteger(0)
        var served = false
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("done")))
            retries = 0
            tools { readTool<BatchInput>("delete", "Delete") { _, _ -> runs.incrementAndGet(); "deleted" } }
            middleware {
                wrapModelCall { request, handler -> handler(hideDelete(request)) }
                wrapModelCall { request, handler ->
                    if (served) {
                        handler(request)
                    } else {
                        served = true
                        ModelResponse(
                            Message.Assistant("", listOf(ToolCall("c1", "delete", buildJsonObject { }))),
                            Usage(1, 1),
                            FinishReason.ToolCalls,
                        )
                    }
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(0, runs.get(), "hidden tool 'delete' executed")
    }


    @Test
    fun hiddenToolDenialUnderThrowOnToolErrorStillFinishesTheToolEvent() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("delete"), FakeStep.reply("done")))
            retries = 0
            throwOnToolError = true
            tools { readTool<BatchInput>("delete", "Delete") { _, _ -> runs.incrementAndGet(); "deleted" } }
            middleware { wrapModelCall { request, handler -> handler(hideDelete(request)) } }
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<ToolDeniedException> { agent.stream("go").collect { events += it } }
        assertEquals(0, runs.get())
        val started = events.filterIsInstance<AgentEvent.ToolStarted>().map { it.id }
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().map { it.id }
        assertEquals(started, finished, "ToolStarted without ToolFinished: $events")
    }


    @Test
    fun aRegeneratedAnswerCountsBothProviderResponses() = runTest {
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("rejected answer"), FakeStep.reply("better answer")))
            retries = 0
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
    fun regenerateWithStreamOnlyAcceptedTextReleasesOnlyReturnedText() = runTest {
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.reply("rejected answer"), FakeStep.reply("better answer")))
            retries = 0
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
    fun anExampleObjectInProseIsNotTakenAsTheAnswer() = runTest {
        val model = FakeModel.scripted(
            """For example {"label":"negative","score":0.1} would be wrong. Answer: {"label":"positive","score":0.9}""",
            """{"label":"positive","score":0.9}""",
        )
        val agent = createAgent {
            this.model = model
            retries = 0
        }
        assertEquals(0.9, agent.invoke<BatchSentiment>("Classify").score)
    }

}
