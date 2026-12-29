package dev.ryvn.kait.mcp

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import io.modelcontextprotocol.kotlin.sdk.types.Tool as McpTool

/** What a model reads of a write that was not sent, because an earlier request for the same write has no known outcome. */
private const val TOLD_NOT_SENT_AGAIN = "Error: An earlier request for exactly this is still unsettled: it may have taken effect, or it may not. " +
    "It was not sent again. Tell the user that the earlier request is being checked. " +
    "Do not say that it failed, and do not say that it was done."

/** An imported booking whose answer was lost, and a model that asks for the same booking again. */
@OptIn(ExperimentalKaitApi::class)
class McpRepeatAfterUnknownTest {
    /** The key of each booking the server got; the first one ends as [first] says, every later one is booked. */
    private val sent = CopyOnWriteArrayList<String>()

    @Volatile
    private var first: () -> CallToolResult = { throw McpException(-32001, "Request timed out") }

    private val server = object : McpToolCaller {
        override suspend fun listTools(): List<McpTool> =
            listOf(McpTool(name = "book", inputSchema = ToolSchema(properties = buildJsonObject { })))

        override suspend fun callTool(name: String, arguments: JsonObject, idempotencyKey: String?): CallToolResult {
            sent += checkNotNull(idempotencyKey)
            return if (sent.size == 1) first() else CallToolResult(listOf(TextContent("booked")))
        }
    }

    private val clock = object : Clock() {
        @Volatile
        var now: Instant = Instant.parse("2026-01-05T10:00:00Z")

        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = now
    }
    private val store = InMemoryExecutionStore(clock = clock)
    private val history = InMemoryCheckpointer()
    private val book = FakeStep.toolCall("book", buildJsonObject { put("hotelId", "h1") })
    private val step = StepKey("tool-call:0:0", 0)

    private suspend fun imported(): List<Tool> =
        mcpTools<Unit>(server, expose = null, readOnly = emptySet()) { _, _, _ -> ToolDecision.Allow }

    private suspend fun agent(model: FakeModel, durable: Boolean = true) = imported().let { tools ->
        createAgent<Unit> {
            this.model = model
            checkpointer = history
            if (durable) executionStore = store
            maxRetries = 0
            tools { addAll(tools) }
        }
    }

    private suspend fun turn(runId: String, times: Int = 1): Pair<Result<Turn>, List<String>> {
        val model = FakeModel.ofSteps(*Array(times) { book }, FakeStep.reply("done"))
        return runCatching { agent(model).start("Book h1", Unit, runId, "chat", owner = null) } to read(model)
    }

    private fun read(model: FakeModel): List<String> =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    private fun assertStopped(turn: Result<Turn>) = assertEquals(
        ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(turn.exceptionOrNull(), "$turn").reason,
    )

    @Test
    fun `invoke sends an unknown booking again under a new key, in the same turn and in the next one`() = runBlocking {
        val model = FakeModel.ofSteps(book, book, FakeStep.reply("done"))
        val same = agent(model, durable = false).invoke("Book h1", Unit, "chat")
        val next = agent(FakeModel.ofSteps(book, FakeStep.reply("done")), durable = false).invoke("Do it again", Unit, "chat")

        assertEquals(listOf("${same.runId}:0:0", "${same.runId}:1:0", "${next.runId}:0:0").map(::sentKey), sent)
        assertEquals(listOf(TOLD_UNKNOWN, "booked"), read(model))
        assertEquals(listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Completed), same.toolCalls.map { it.outcome })
    }

    @Test
    fun `a durable turn does not send an unknown booking again, and the next run sends it under a new key`() = runBlocking {
        val (stopped, told) = turn("r1", times = 2)
        assertStopped(stopped)
        assertIs<Turn.Completed>(turn("r2").first.getOrThrow())

        assertEquals(listOf("r1:0:0", "r2:0:0").map(::sentKey), sent)
        assertEquals(listOf(TOLD_UNKNOWN, TOLD_NOT_SENT_AGAIN), told)
        assertEquals(listOf("r1:0:0"), store.openWrites().map { it.unknown.key })
    }

    @Test
    fun `a booking that a person settled is sent again under a new key, whatever it was settled as`() = runBlocking {
        for (landed in listOf(true, false)) {
            sent.clear()
            assertStopped(turn("first-$landed").first)
            clock.now = clock.now.plusSeconds(11 * 60)
            if (landed) store.reconcileCompleted("first-$landed", step, "booked, no. 9") else store.reconcileFailed("first-$landed", step, "no booking")

            assertIs<Turn.Completed>(turn("second-$landed").first.getOrThrow())

            assertEquals(listOf("first-$landed:0:0", "second-$landed:0:0").map(::sentKey), sent)
        }
    }

    @Test
    fun `an error answer that does not say unknown ends the booking failed, and nothing stops the next one`() = runBlocking {
        first = { CallToolResult(listOf(TextContent("the hotel did not answer")), isError = true) }

        val (turn, told) = turn("r1", times = 2)

        assertEquals(
            listOf(ToolCallOutcome.Failed, ToolCallOutcome.Completed),
            assertIs<Turn.Completed>(turn.getOrThrow()).result.toolCalls.map { it.outcome },
        )
        assertEquals("booked", told.last())
        assertEquals(2, sent.size)
        assertEquals(emptyList(), store.openWrites())
    }
}
