@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private class NoFields

/** A call to a tool that does not exist, or was not offered, answers with the tools the model was offered in that request, and no others. */
class UnknownToolTextTest {
    private fun missing() = FakeStep.toolCall("missing", JsonObject(emptyMap()))

    private fun <C> ToolsBuilder<C>.named(vararg names: String) = names.forEach { name -> readTool<NoFields>(name, name) { _ -> name } }

    private fun AgentResult.output(): String = messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun `the text names the tools of that request in its order, and never one hidden from the model`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(missing(), FakeStep.reply("done"))
            tools { named("search", "delete_account", "lookup", "report") }
            middleware {
                wrapModelCall { request, handler ->
                    handler(request.withTools(request.tools.filter { it.name != "delete_account" }.reversed()))
                }
            }
        }
        assertEquals("Error: Unknown tool 'missing'. Tools you can call: report, lookup, search.", agent.invoke("go").output())
    }

    @Test
    fun `a call to a tool that was not offered is refused with the tools that were`() = runTest {
        for ((shown, callable) in listOf(listOf("lookup", "search") to "Tools you can call: lookup, search", emptyList<String>() to "There is no tool you can call")) {
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall("delete_account", JsonObject(emptyMap())), FakeStep.reply("done"))
                tools { named("search", "delete_account", "lookup") }
                middleware {
                    wrapModelCall { request, handler -> handler(request.withTools(shown.map { name -> request.tools.single { it.name == name } })) }
                }
            }
            assertEquals(
                "Error: tool call denied: tool 'delete_account' was not offered in the model request at this step. $callable",
                agent.invoke("go").output(),
            )
        }
    }

    @Test
    fun `an agent with no tools says there is none to call`() = runTest {
        val agent = createAgent { model = FakeModel.ofSteps(missing(), FakeStep.reply("done")) }
        assertEquals("Error: Unknown tool 'missing'. There is no tool you can call.", agent.invoke("go").output())
    }

    @Test
    fun `at most 50 names are listed, in the loop and through an unmanaged port alike`() = runTest {
        for (count in listOf(50, 53)) {
            val names = List(count) { "tool_$it" }.toTypedArray()
            val shown = names.take(50).joinToString()
            val expected = "Error: Unknown tool 'missing'. Tools you can call: $shown" + if (count > 50) " and 3 more." else "."

            val agent = createAgent {
                model = FakeModel.ofSteps(missing(), FakeStep.reply("done"))
                tools { named(*names) }
            }
            assertEquals(expected, agent.invoke("go").output())

            val port = ToolsBuilder<Unit>().apply { named(*names) }.build().asUnmanagedPort(context = null, runId = "run-1")
            assertEquals(expected, port.call(ToolCall("c1", "missing", JsonObject(emptyMap())), step = 0, index = 0).text)
        }
        val empty = emptyList<Tool>().asUnmanagedPort(context = null, runId = "run-1")
        assertEquals(
            "Error: Unknown tool 'missing'. There is no tool you can call.",
            empty.call(ToolCall("c1", "missing", JsonObject(emptyMap())), step = 0, index = 0).text,
        )
    }

    @Test
    fun `a run scope's port names the tools of the model call at that step, and none where no model was asked`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(missing())
            tools { named("search", "delete_account") }
        }
        val (asked, unasked) = agent.runScope {
            val offered = tools.tools.filter { it.name == "search" }
            val reply = this.model.complete(ModelPortRequest(listOf(Message.User("go"))).withTools(offered))
            val call = reply.message.toolCalls.single()
            tools.call(call, step = 0, index = 0) to tools.call(call, step = 5, index = 0)
        }
        assertEquals("Error: Unknown tool 'missing'. Tools you can call: search.", asked.text)
        assertEquals("Error: Unknown tool 'missing'.", unasked.text)
    }

    @Test
    fun `a turn resumed in the middle of a step still names the tools in registration order`() = runBlocking {
        val store = InMemoryExecutionStore()
        lateinit var job: Job
        val outputs = mutableListOf<String>()
        fun agent(stops: Boolean) = createAgent {
            model = FakeModel { request ->
                val read = request.messages.filterIsInstance<Message.ToolOutput>()
                outputs += read.map { it.text }
                if (read.isNotEmpty()) {
                    ModelResponse(Message.Assistant("done"))
                } else {
                    val calls = listOf("zebra", "missing").map { ToolCall("call-$it", it, JsonObject(emptyMap())) }
                    ModelResponse(Message.Assistant("", calls), finishReason = FinishReason.ToolCalls)
                }
            }
            executionStore = store
            tools {
                readTool<NoFields>("zebra", "Zebra") { _ ->
                    if (stops) job.cancel()
                    currentCoroutineContext().ensureActive()
                    "striped"
                }
                named("ant")
            }
        }
        job = launch(start = CoroutineStart.LAZY) { agent(stops = true).start("go", "r1", owner = null) }
        job.start()
        job.join()
        assertTrue(job.isCancelled && outputs.isEmpty(), "the turn ran past its tool step: $outputs")

        assertIs<Turn.Completed>(agent(stops = false).resume("r1", owner = null))
        assertEquals(listOf("striped", "Error: Unknown tool 'missing'. Tools you can call: zebra, ant."), outputs)
    }
}
