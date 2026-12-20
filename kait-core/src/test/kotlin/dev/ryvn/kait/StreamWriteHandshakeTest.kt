@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class HandshakeOrder(val id: String)

class StreamWriteHandshakeTest {

    private fun createThenAnswer() = FakeModel.ofSteps(
        FakeStep.ToolCallStep(id = "call_a", name = "create", arguments = buildJsonObject { put("id", "a") }, text = "Creating"),
        FakeStep.reply("created"),
    )

    /** First turn asks for one `create` call per id at once; the next turn answers "done". */
    private fun createAllAtOnce(vararg ids: String) = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
            ModelResponse(
                Message.Assistant("", ids.map { ToolCall("call_$it", "create", buildJsonObject { put("id", it) }) }),
                Usage(1, 1),
                FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
        }
    }

    private fun agentWithWrite(
        model: ChatModel,
        parallel: Boolean = false,
        handler: suspend (HandshakeOrder) -> String,
    ) = createAgent {
        this.model = model
        maxRetries = 0
        tools {
            writeTool<HandshakeOrder>(
                "create", "Create an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "create-${input.id}" },
                parallel = parallel,
            ) { input, _, _ -> handler(input) }
        }
    }

    @Test
    fun `a running write handler always finds its ToolStarted already taken by the collector, over 200 cancelled streams`() =
        runBlocking {
            repeat(200) { run ->
                val slowCollector = run % 2 == 1
                val got = CopyOnWriteArrayList<AgentEvent>()
                val collectorHadStarted = CompletableDeferred<Boolean>()
                val agent = agentWithWrite(createThenAnswer()) {
                    collectorHadStarted.complete(got.any { it is AgentEvent.ToolStarted })
                    awaitCancellation()
                }
                val collection = launch(Dispatchers.Default) {
                    agent.stream("go").collect { event ->
                        if (slowCollector) delay(2)
                        got += event
                    }
                }
                val taken = withTimeout(10.seconds) { collectorHadStarted.await() }
                collection.cancelAndJoin()
                assertTrue(taken, "run $run (slow collector $slowCollector): the write started before the collector took ToolStarted")
                assertEquals(listOf("call_a"), got.filterIsInstance<AgentEvent.ToolStarted>().map { it.id }, "run $run")
                assertTrue(got.none { it is AgentEvent.ToolFinished }, "run $run: $got")
            }
        }

    @Test
    fun `a write does not start when the collector is cancelled while ToolStarted is still buffered`() = runBlocking {
        val handlerRuns = AtomicInteger()
        val holdingToken = CompletableDeferred<Unit>()
        val agent = agentWithWrite(createThenAnswer()) {
            handlerRuns.incrementAndGet()
            "created"
        }
        val collection = launch(Dispatchers.Default) {
            agent.stream("go").collect { event ->
                if (event is AgentEvent.Token) {
                    holdingToken.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        withTimeout(10.seconds) { holdingToken.await() }
        delay(200)
        collection.cancelAndJoin()
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `a write does not start when the collector is cancelled before its ToolStarted emit returns`() = runBlocking {
        val handlerRuns = AtomicInteger()
        val holdingStarted = CompletableDeferred<Unit>()
        val agent = agentWithWrite(createThenAnswer()) {
            handlerRuns.incrementAndGet()
            "created"
        }
        val collection = launch(Dispatchers.Default) {
            agent.stream("go").collect { event ->
                if (event is AgentEvent.ToolStarted) {
                    holdingStarted.complete(Unit)
                    awaitCancellation()
                }
            }
        }
        withTimeout(10.seconds) { holdingStarted.await() }
        delay(200)
        collection.cancelAndJoin()
        assertEquals(0, handlerRuns.get())
    }

    @Test
    fun `each parallel write starts after the collector took its own ToolStarted and the sequence stays in order`() =
        runBlocking {
            val log = Collections.synchronizedList(mutableListOf<String>())
            val agent = agentWithWrite(createAllAtOnce("a", "b", "c"), parallel = true) { input ->
                log += "ran:${input.id}"
                "created ${input.id}"
            }
            val got = mutableListOf<AgentEvent>()
            withTimeout(10.seconds) {
                agent.stream("go").collect { event ->
                    if (event is AgentEvent.ToolStarted) log += "started:${event.arguments.getValue("id").jsonPrimitive.content}"
                    got += event
                }
            }
            for (id in listOf("a", "b", "c")) {
                val started = log.indexOf("started:$id")
                val ran = log.indexOf("ran:$id")
                assertTrue(started in 0 until ran, "write $id ran before the collector took its ToolStarted: $log")
            }
            assertEquals(3, got.filterIsInstance<AgentEvent.ToolFinished>().count { it.outcome == ToolCallOutcome.Completed })
            assertEquals("done", (got.last() as AgentEvent.Completed).text)
            assertEquals(got.indices.map { it.toLong() }, got.map { it.sequence })
        }

    @Test
    fun `invoke runs parallel writes with no collector to wait for`() = runBlocking {
        val runs = AtomicInteger()
        val agent = agentWithWrite(createAllAtOnce("a", "b", "c"), parallel = true) { input ->
            runs.incrementAndGet()
            "created ${input.id}"
        }
        val result = withTimeout(10.seconds) { agent.invoke("go") }
        assertEquals("done", result.text)
        assertEquals(3, runs.get())
    }
}
