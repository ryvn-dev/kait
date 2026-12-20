package dev.ryvn.kait.middleware

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class ConcurrentRunMiddlewareTest {

    private val messageCount = TokenEstimator { it.size }

    private val city = buildJsonObject { put("city", "A") }

    private fun history(thread: String): List<Message> = listOf(
        Message.User("$thread-u1"),
        Message.Assistant("a1"),
        Message.User("$thread-u2"),
        Message.Assistant("a2"),
        Message.User("$thread-u3"),
        Message.Assistant("a3"),
    )

    @Test
    fun `two concurrent runs on one agent keep summarization limit and budget state apart`() = runTest {
        val firstParked = CompletableDeferred<Unit>()
        val secondDone = CompletableDeferred<Unit>()
        val summarizer = FakeModel { request ->
            val transcript = (request.messages[1] as Message.User).text
            val firstUser = transcript.substringAfter("User: ").substringBefore("\n")
            ModelResponse(Message.Assistant("summary of $firstUser"), Usage(1, 1))
        }
        val model = FakeModel { request ->
            val last = request.messages.last()
            if (last is Message.User) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("c-${last.text}", "lookup", city))),
                    Usage(5, 5),
                    FinishReason.ToolCalls,
                )
            } else {
                if (last is Message.ToolOutput && last.toolCallId == "c-t1-u4") {
                    firstParked.complete(Unit)
                    secondDone.await()
                }
                ModelResponse(Message.Assistant("reply"), Usage(5, 5))
            }
        }
        val checkpointer = InMemoryCheckpointer()
        checkpointer.save("t1", history("t1"))
        checkpointer.save("t2", history("t2"))
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(summarizationMiddleware(summarizer, triggerTokens = 4, keepMessages = 3, estimator = messageCount))
                use(modelCallLimitMiddleware(2))
                use(budgetMiddleware(maxTokens = 25))
            }
        }

        val first = async { agent.invoke("t1-u4", conversationId = "t1") }
        firstParked.await()
        val second = agent.invoke("t2-u4", conversationId = "t2")
        secondDone.complete(Unit)
        val firstResult = first.await()

        assertEquals("reply", firstResult.text)
        assertEquals("reply", second.text)
        assertEquals(2, summarizer.requests.size)
        assertEquals(Usage(11, 11), firstResult.usage)
        assertEquals(Usage(11, 11), second.usage)
        for (thread in listOf("t1", "t2")) {
            assertEquals(
                listOf(
                    Message.User("Here is a summary of the conversation to date:\n\nsummary of $thread-u1"),
                    Message.User("$thread-u3"),
                    Message.Assistant("a3"),
                    Message.User("$thread-u4"),
                    Message.Assistant("", listOf(ToolCall("c-$thread-u4", "lookup", city))),
                    Message.ToolOutput("c-$thread-u4", "pong", toolName = "lookup"),
                    Message.Assistant("reply"),
                ),
                checkpointer.load(thread),
            )
        }
    }
}
