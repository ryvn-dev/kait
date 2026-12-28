@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.MiddlewareBuilder
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.GuardrailResult
import dev.ryvn.kait.middleware.inputGuardrailMiddleware
import dev.ryvn.kait.middleware.outputGuardrailMiddleware
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.middleware.toolOutputLimitMiddleware
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.ProcessStopped
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** A turn over SQLite that wrote, saved its conversation and could not store its finish, continued by a new process. */
@Tag(ALSO_WITH_CODEC)
class FailedFinishTest {
    private val directory: File = Files.createTempDirectory("kait-failed-finish").toFile()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val written = CopyOnWriteArrayList<String>()

    private fun source() = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "turns.db").path}" }

    private fun runs() = JdbcExecutionStore(source(), JdbcDialect.Sqlite)

    private fun conversations() = JdbcConversationStore(source(), JdbcDialect.Sqlite)

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    private fun agent(store: ExecutionStore, hooks: MiddlewareBuilder<String>.() -> Unit): Agent<String> = createAgent<String> {
        model = FakeModel { request ->
            if (request.messages.last() is Message.ToolOutput) {
                ModelResponse(Message.Assistant("booked"))
            } else {
                val call = ToolCall("c${request.messages.size}", "create_booking", buildJsonObject { put("hotel", "hotel-1") })
                ModelResponse(Message.Assistant("", listOf(call)), finishReason = FinishReason.ToolCalls)
            }
        }
        executionStore = store
        checkpointer = ConversationStoreCheckpointer(conversations())
        tools {
            writeTool<FinishedBooking>(
                "create_booking", "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, _ -> "book:${request.hotel}" },
            ) { request, _, _ ->
                written += request.hotel
                "booked ${request.hotel}"
            }
        }
        middleware(hooks)
    }

    private suspend fun assertResumes(hooks: MiddlewareBuilder<String>.() -> Unit) {
        runs().createSchema()
        conversations().createSchema()
        val down = FaultyStore(runs()).apply { fail(StorePoint.RunFinish) }
        assertFailsWith<StoreConnectionException> { agent(down, hooks).start("Book it", "alice", "r1", "t1", owner) }
        val stops = FaultyStore(runs()).apply { stopAt(StorePoint.RunFinish) }
        assertFailsWith<ProcessStopped> { agent(stops, hooks).resume("r1", "alice", owner) }
        val saved = conversations().load("t1")
        assertEquals("booked", (saved.messages.last() as Message.Assistant).text)
        assertEquals(RunStatus.Running, runs().loadRun("r1")!!.run.status)

        val resumed = assertIs<Turn.Completed>(agent(runs(), hooks).resume("r1", "alice", owner))

        assertEquals("booked", resumed.result.text)
        assertEquals(RunStatus.Finished, runs().loadRun("r1")!!.run.status)
        assertEquals(saved, conversations().load("t1"), "the resume saved the conversation again")
        assertEquals(listOf("hotel-1"), written)

        assertIs<Turn.Completed>(agent(runs(), hooks).start("Once more", "alice", "r2", "t1", owner))
        assertEquals(2, conversations().load("t1").messages.count { it is Message.User })
    }

    @Test
    fun `a turn with an afterModel hook is finished by a resume after its finish was not stored`() = runBlocking {
        assertResumes { afterModel { state -> state } }
    }

    @Test
    fun `a turn under guardrails, tool limits and summaries is finished by a resume after its finish was not stored`() = runBlocking {
        assertResumes {
            use(inputGuardrailMiddleware("input") { _: String -> GuardrailResult.Pass })
            use(outputGuardrailMiddleware("output") { _: String -> GuardrailResult.Pass })
            use(toolTimeoutMiddleware(5.seconds))
            use(toolOutputLimitMiddleware(1_000))
            use(summarizationMiddleware(FakeModel.scripted("unused"), triggerTokens = 1_000_000, estimator = TokenEstimator { it.size }))
        }
    }
}

@Serializable
private data class FinishedBooking(val hotel: String)
