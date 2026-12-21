@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@Serializable
internal data class DuplicateItem(val item: String)

/** A tool call runs its handler at most once per run, however often middleware calls it or a stream is collected. */
class ToolDuplicateHandlerTest {
    private val runs = AtomicInteger()

    private fun lookup(): FakeStep = FakeStep.toolCall("lookup", buildJsonObject { put("item", "x") })

    private fun agent(chatModel: ChatModel, configure: AgentBuilder<Unit>.() -> Unit = {}): SimpleAgent = createAgent {
        model = chatModel
        maxRetries = 0
        tools {
            readTool<DuplicateItem>("lookup", "Look up an item") { input ->
                runs.incrementAndGet()
                "found ${input.item}"
            }
        }
        configure()
    }

    @Test
    fun `a middleware that calls its handler twice runs the tool once and gets KAIT-E120 the second time`() = runTest {
        var second: Throwable? = null
        val agent = agent(FakeModel.ofSteps(lookup(), FakeStep.reply("done"))) {
            middleware {
                wrapToolCall { request, handler ->
                    val first = handler(request)
                    second = runCatching { handler(request) }.exceptionOrNull()
                    first
                }
            }
        }

        val events = agent.stream("go").toList()

        assertEquals(1, runs.get())
        val misuse = assertIs<KaitConfigurationException>(second)
        assertEquals("KAIT-E120", misuse.code)
        assertTrue("more than once" in misuse.message!!, misuse.message)
        assertEquals(1, events.filterIsInstance<AgentEvent.ToolStarted>().size)
        assertEquals("found x", events.filterIsInstance<AgentEvent.ToolFinished>().single().result)
    }

    @Test
    fun `a handler kept and called after its call finished runs nothing and gets KAIT-E120`() = runTest {
        var kept: (suspend (ToolCallRequest) -> ToolResult)? = null
        var keptRequest: ToolCallRequest? = null
        val agent = agent(FakeModel.ofSteps(lookup(), FakeStep.reply("done"))) {
            middleware {
                wrapToolCall { request, handler ->
                    kept = handler
                    keptRequest = request
                    handler(request)
                }
            }
        }

        agent.invoke("go")
        val late = assertFailsWith<KaitConfigurationException> { kept!!(keptRequest!!) }

        assertEquals("KAIT-E120", late.code)
        assertTrue("after the tool call finished" in late.message!!, late.message)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cold stream collected twice is two runs with distinct run ids, each running the tool once`() = runTest {
        val model = FakeModel.ofSteps(lookup(), FakeStep.reply("one"), lookup(), FakeStep.reply("two"))
        val flow = agent(model).stream("go")

        val first = flow.toList()
        val afterFirst = runs.get()
        val second = flow.toList()

        assertEquals(1, afterFirst)
        assertEquals(2, runs.get())
        assertEquals(4, model.requests.size)
        val firstRun = first.map { it.runId }.toSet().single()
        val secondRun = second.map { it.runId }.toSet().single()
        assertNotEquals(firstRun, secondRun)
        assertEquals(listOf("one", "two"), listOf(first, second).map { it.filterIsInstance<AgentEvent.Completed>().single().text })
    }
}
