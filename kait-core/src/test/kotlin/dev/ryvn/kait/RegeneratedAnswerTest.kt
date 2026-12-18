package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class RegeneratedAnswerTest {

    @Test
    fun `regenerating an answer in wrapModelCall does not rerun tools completed at earlier steps`() = runTest {
        val runs = AtomicInteger(0)
        val model = FakeModel(
            listOf(FakeStep.toolCall("ping"), FakeStep.reply("rejected"), FakeStep.reply("accepted")),
        )
        val agent = createAgent {
            this.model = model
            retries = 0
            tools { readTool<BatchInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.text == "rejected") handler(request) else first
                }
            }
        }
        assertEquals("accepted", agent.invoke("go").text)
        assertEquals(1, runs.get())
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `tool calls of a response that wrapModelCall replaced never run`() = runTest {
        val runs = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("ping"), FakeStep.reply("accepted")))
            retries = 0
            tools { readTool<BatchInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.toolCalls.isNotEmpty()) handler(request) else first
                }
            }
        }
        assertEquals("accepted", agent.invoke("go").text)
        assertEquals(0, runs.get())
    }
}
