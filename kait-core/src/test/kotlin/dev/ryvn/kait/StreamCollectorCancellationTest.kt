package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class CollectorOrder(val id: String)

class StreamCollectorCancellationTest {

    private class Observed(val events: List<AgentEvent>, val handlerCancelled: Boolean, val ends: List<RunEnd>)

    private fun cancelCollectorDuring(toolName: String): Observed = runBlocking {
        val started = CompletableDeferred<Unit>()
        var handlerCancelled = false
        val ends = Collections.synchronizedList(mutableListOf<RunEnd>())
        val events = Collections.synchronizedList(mutableListOf<AgentEvent>())
        val suspendForever: suspend () -> String = {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                handlerCancelled = true
            }
        }
        val agent = createAgent {
            model = FakeModel { _ ->
                ModelResponse(Message.Assistant("", listOf(ToolCall("c1", toolName, buildJsonObject { put("id", "o-1") }))))
            }
            maxRetries = 0
            tools {
                writeTool<CollectorOrder>(
                    "charge", "Charge an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge-${input.id}" },
                ) { _, _, _ -> suspendForever() }
                readTool<CollectorOrder>("lookup", "Look up an order") { _, _ -> suspendForever() }
            }
            middleware {
                afterAgent { state, end, _ ->
                    ends += end
                    state
                }
            }
        }
        val collection = async { agent.stream("go").collect { events += it } }
        withTimeout(10.seconds) { started.await() }
        collection.cancel()
        assertFailsWith<CancellationException> { collection.await() }
        Observed(events.toList(), handlerCancelled, ends.toList())
    }

    @Test
    fun `cancelling the collector during a write delivers no ToolFinished and ends the run cancelled`() {
        val observed = cancelCollectorDuring("charge")
        assertEquals(listOf("c1"), observed.events.map { (it as AgentEvent.ToolStarted).id })
        assertEquals(true, observed.handlerCancelled)
        assertEquals(listOf<RunEnd>(RunEnd.Cancelled), observed.ends)
    }

    @Test
    fun `cancelling the collector during a read delivers no ToolFinished and ends the run cancelled`() {
        val observed = cancelCollectorDuring("lookup")
        assertEquals(listOf("c1"), observed.events.map { (it as AgentEvent.ToolStarted).id })
        assertEquals(true, observed.handlerCancelled)
        assertEquals(listOf<RunEnd>(RunEnd.Cancelled), observed.ends)
    }
}
