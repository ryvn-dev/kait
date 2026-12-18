package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuditRegressionTest {

    private fun twoCalls() = Message.Assistant(
        "",
        listOf(
            ToolCall("c1", "t", buildJsonObject { put("city", "A") }),
            ToolCall("c2", "t", buildJsonObject { put("city", "B") }),
        ),
    )

    private fun twoToolAgent(): SimpleAgent = createAgent {
        model = FakeModel { request ->
            if (request.messages.last() is Message.ToolResult) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(twoCalls(), Usage(), FinishReason.TOOL_CALLS)
            }
        }
        tools { tool<CityInput>("t", "t") { "r-${it.city}" } }
    }

    @Test
    fun `stream with two parallel tool calls completes`() = runTest {
        val events = twoToolAgent().stream("go").toList()
        assertEquals(2, events.filterIsInstance<AgentEvent.ToolStarted>().size)
        assertEquals(
            setOf("r-A", "r-B"),
            events.filterIsInstance<AgentEvent.ToolFinished>().map { it.result }.toSet(),
        )
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertEquals("done", completed.text)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun `collector exception on token propagates as-is without retry`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                emit(ModelChunk(textDelta = "Hi"))
                emit(ModelChunk(finishReason = FinishReason.STOP))
            }
        }
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<IOException> {
            agent.stream("hi").collect {
                if (it is AgentEvent.Token) throw IOException("client disconnected")
            }
        }
        assertEquals("client disconnected", error.message)
        assertEquals(1, calls)
    }

    @Test
    fun `collector exception on tool event propagates as-is`() = runTest {
        val error = assertFailsWith<IOException> {
            twoToolAgent().stream("go").collect {
                if (it is AgentEvent.ToolFinished) throw IOException("client disconnected")
            }
        }
        assertEquals("client disconnected", error.message)
    }

    @Test
    fun `default retries do not duplicate streamed tokens`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                emit(ModelChunk(textDelta = "Hel"))
                throw ProviderException(null, "connection reset")
            }
        }
        val agent = createAgent { this.model = model }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<ProviderException> {
            agent.stream("hi").collect { events += it }
        }
        assertEquals("connection reset", error.message)
        assertEquals(
            "Hel",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(1, calls)
    }

    @Test
    fun `streaming retry still applies before the first chunk`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                if (calls == 1) throw ProviderException(503, "provider unavailable")
                emit(ModelChunk(textDelta = "Hello world"))
                emit(ModelChunk(finishReason = FinishReason.STOP))
            }
        }
        val agent = createAgent { this.model = model }
        val events = agent.stream("hi").toList()
        assertEquals(
            "Hello world",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(2, calls)
        assertTrue(events.last() is AgentEvent.Completed)
    }
}
