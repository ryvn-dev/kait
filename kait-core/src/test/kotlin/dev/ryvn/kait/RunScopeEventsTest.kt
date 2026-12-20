@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class EventCity(val city: String)

class RunScopeEventsTest {
    private val city = buildJsonObject { put("city", "Taipei") }
    private val events = CopyOnWriteArrayList<AgentEvent>()
    private val lookups = AtomicInteger()

    private fun agent(vararg steps: FakeStep, acceptedOnly: Boolean = false) = createAgent {
        model = FakeModel.ofSteps(*steps)
        streamOnlyAcceptedText = acceptedOnly
        tools {
            readTool<EventCity>("lookup", "Look up the weather") { input ->
                lookups.incrementAndGet()
                "sunny in ${input.city}"
            }
        }
    }

    private fun weather(tools: List<ToolSpec>) =
        ModelPortRequest(listOf(Message.User("weather?"))).withTools(tools)

    private fun assertEnvelopes(runId: String) {
        assertEquals(List(events.size) { runId }, events.map { it.runId })
        assertEquals(List(events.size) { it.toLong() }, events.map { it.sequence })
        assertEquals(events.size, events.map { it.eventId }.filter { it.isNotEmpty() }.toSet().size)
        assertTrue(events.all { it.schemaVersion == 2 })
    }

    @Test
    fun `the collector gets tool events for port tool calls and tokens for streamed port calls, and no terminal event`() = runTest {
        val agent = agent(
            FakeStep.ToolCallStep(id = "c1", name = "lookup", arguments = city),
            FakeStep.Reply("Sunny in Taipei").withChunks(listOf("Sunny", " in Taipei")),
        )
        var scopeId = ""
        agent.runScope(Unit, events = { events += it }) {
            scopeId = runId
            val asked = model.complete(weather(tools.tools))
            tools.call(asked.message.toolCalls.single(), 0, 0)
            model.stream(ModelPortRequest(listOf(Message.User("summarise")))).toList()
        }
        assertEquals(
            listOf(
                AgentEvent.ToolStarted("c1", "lookup", city),
                AgentEvent.ToolFinished("c1", "lookup", "sunny in Taipei", isError = false),
                AgentEvent.Token("Sunny"),
                AgentEvent.Token(" in Taipei"),
            ),
            events,
        )
        assertEnvelopes(scopeId)
    }

    @Test
    fun `a tool the request did not offer is reported as started and rejected`() = runTest {
        val agent = agent(FakeStep.ToolCallStep(id = "c1", name = "lookup", arguments = city))
        agent.runScope(Unit, events = { events += it }) {
            val asked = model.complete(weather(emptyList()))
            tools.call(asked.message.toolCalls.single(), 0, 0)
        }
        assertEquals(0, lookups.get())
        assertEquals(listOf("lookup", "lookup"), events.map { (it as? AgentEvent.ToolStarted)?.name ?: (it as AgentEvent.ToolFinished).name })
        assertEquals(ToolCallOutcome.Rejected, (events.last() as AgentEvent.ToolFinished).outcome)
    }

    @Test
    fun `child scopes send their events to the same collector under the root run id, continuing the sequence`() = runTest {
        val agent = agent()
        var root = ""
        agent.runScope(Unit, events = { events += it }) {
            root = runId
            tools.call(ToolCall("r1", "lookup", city), 0, 0)
            childScope { tools.call(ToolCall("c1", "lookup", city), 1, 0) }
        }
        assertEquals(listOf("r1", "r1", "c1", "c1"), events.map { (it as? AgentEvent.ToolStarted)?.id ?: (it as AgentEvent.ToolFinished).id })
        assertEnvelopes(root)
    }

    @Test
    fun `with streamOnlyAcceptedText a streamed port call sends the accepted text as one token after afterModel`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello there")
            streamOnlyAcceptedText = true
            middleware {
                afterModel { state ->
                    val answer = state.messages.last() as Message.Assistant
                    state.withMessages(state.messages.dropLast(1) + Message.Assistant(answer.text.uppercase()))
                }
            }
        }
        val chunks = agent.runScope(Unit, events = { events += it }) {
            model.stream(ModelPortRequest(listOf(Message.User("hi")))).toList()
        }
        assertEquals(listOf("HELLO THERE", ""), chunks.map { it.textDelta })
        assertEquals(listOf<AgentEvent>(AgentEvent.Token("HELLO THERE")), events)
    }

    @Test
    fun `concurrent port calls deliver events one at a time, in sequence order`() = runTest {
        val agent = agent()
        val delivering = AtomicInteger()
        val overlaps = AtomicInteger()
        agent.runScope(Unit, events = { event ->
            if (delivering.incrementAndGet() > 1) overlaps.incrementAndGet()
            delay(10)
            events += event
            delivering.decrementAndGet()
        }) {
            coroutineScope {
                (0 until 4).map { index -> async { tools.call(ToolCall("c$index", "lookup", city), 0, index) } }.awaitAll()
            }
        }
        assertEquals(0, overlaps.get())
        assertEquals(8, events.size)
        assertEquals((0L until 8L).toList(), events.map { it.sequence })
    }

    @Test
    fun `a collector failure fails the port call that emitted it`() = runTest {
        val agent = agent()
        val failure = assertFailsWith<IllegalStateException> {
            agent.runScope(Unit, events = { event -> if (event is AgentEvent.ToolStarted) error("collector down") }) {
                tools.call(ToolCall("c1", "lookup", city), 0, 0)
            }
        }
        assertEquals("collector down", failure.message)
        assertEquals(0, lookups.get())
    }

    @Test
    fun `a nested invoke and KaitRun callModel send nothing to the scope's collector`() = runTest {
        val helper = FakeModel.scripted("judged")
        val agent = createAgent {
            model = FakeModel.scripted("nested answer")
        }
        agent.runScope(Unit, events = { events += it }) {
            assertEquals("nested answer", agent.invoke("hi").text)
            currentCoroutineContext()[KaitRun]!!.callModel(ModelRequest(helper, listOf(Message.User("judge"))))
        }
        assertEquals(emptyList<AgentEvent>(), events.toList())
    }
}
