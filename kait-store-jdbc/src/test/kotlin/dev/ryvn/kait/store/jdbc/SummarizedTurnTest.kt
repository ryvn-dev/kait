@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.summarizationMiddleware
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/** A turn whose history `summarizationMiddleware` made shorter before it stopped, resumed by an agent built anew. */
@Tag(ALSO_WITH_CODEC)
class SummarizedTurnTest {
    private val directory: File = Files.createTempDirectory("kait-summarized-turn").toFile()
    private val databases = AtomicInteger()
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val old = List(6) { if (it % 2 == 0) Message.User("question $it") else Message.Assistant("answer $it") }
    private val asked = Message.User("Book it")
    private val draft = Message.Assistant("DRAFT")
    private val feedback = Message.User("Fix it")

    @AfterEach
    fun deleteDatabases() {
        directory.deleteRecursively()
    }

    private suspend fun onEachStore(test: suspend Process.() -> Unit) {
        Process("memory", InMemoryExecutionStore().let { { it } }, InMemoryConversationStore().let { { it } }).test()
        val database = File(directory, "turn-${databases.incrementAndGet()}.db").path
        fun source() = SQLiteDataSource().apply { url = "jdbc:sqlite:$database" }
        JdbcExecutionStore(source(), JdbcDialect.Sqlite).createSchema()
        JdbcConversationStore(source(), JdbcDialect.Sqlite).createSchema()
        Process("sqlite", { JdbcExecutionStore(source(), JdbcDialect.Sqlite) }, { JdbcConversationStore(source(), JdbcDialect.Sqlite) }).test()
    }

    /** One turn over [old] with the scripted replies; each agent is built as a new process would build it. */
    private inner class Process(val name: String, val executions: () -> ExecutionStore, val conversations: () -> ConversationStore) {
        val requests = CopyOnWriteArrayList<ModelRequest>()
        val summarized = CopyOnWriteArrayList<ModelRequest>()
        val booked = CopyOnWriteArrayList<String>()

        fun model(vararg script: ModelResponse, atEnd: () -> ModelResponse = { ModelResponse(Message.Assistant("done")) }): ChatModel {
            val next = AtomicInteger()
            return FakeModel { request ->
                requests += request
                script.getOrElse(next.getAndIncrement()) { atEnd() }
            }
        }

        fun agent(model: ChatModel): Agent<String> = createAgent<String> {
            this.model = model
            executionStore = executions()
            checkpointer = ConversationStoreCheckpointer(conversations())
            middleware {
                val summarizer = FakeModel { request ->
                    summarized += request
                    ModelResponse(Message.Assistant("S${summarized.size}"))
                }
                use(summarizationMiddleware(summarizer, triggerTokens = 6, keepMessages = 2, estimator = TokenEstimator { it.size }))
                afterModel { state ->
                    if ((state.messages.last() as? Message.Assistant)?.text == draft.text) reask(feedback.text)
                    state
                }
            }
            tools {
                readTool<SummarizedSearch>("find_hotels", "Find hotels in a city") { _ -> "hotel-1" }
                writeTool<SummarizedBooking>(
                    "note", "Note the hotel",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, _ -> "note:${request.hotel}" },
                ) { request, _, _ ->
                    booked += "note ${request.hotel}"
                    "noted"
                }
                writeTool<SummarizedBooking>(
                    "create_booking", "Book a hotel",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, _ -> "book:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, principal -> principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "v1" },
                        approvers = { _, by -> by == "manager" },
                        expiresIn = 30.minutes,
                    ),
                ) { request, _, _ ->
                    booked += request.hotel
                    "booked"
                }
            }
        }

        suspend fun start(model: ChatModel): Turn {
            conversations().save("t1", old, VersionedConversation.NO_VERSION)
            return agent(model).start("Book it", "alice", "turn-1", "t1", owner)
        }

        suspend fun resume(vararg decisions: ApprovalDecision): List<Message> {
            val messages = assertIs<Turn.Completed>(agent(model()).resume("turn-1", "alice", owner, *decisions), name).result.messages
            assertEquals(messages, conversations().load("t1").messages, name)
            assertEquals(RunStatus.Finished, executions().loadRun("turn-1")!!.run.status, name)
            return messages
        }
    }

    private fun summary(number: Int) = Message.User("Here is a summary of the conversation to date:\n\nS$number")

    private fun call(id: String, tool: String) = Message.Assistant(
        "",
        listOf(ToolCall(id, tool, buildJsonObject { if (tool == "find_hotels") put("city", "Lisbon") else put("hotel", "hotel-1") })),
    )

    private fun reply(message: Message.Assistant) =
        ModelResponse(message, finishReason = if (message.toolCalls.isEmpty()) FinishReason.Stop else FinishReason.ToolCalls)

    private fun approve(turn: Turn) =
        ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(turn).approvals.single().approvalId, by = "manager")

    @Test
    fun `a turn that paused for an approval after a summary completes with the shortened history`(): Unit = runBlocking {
        onEachStore {
            val booking = call("c1", "create_booking")
            val decision = approve(start(model(reply(booking))))
            assertEquals(listOf(summary(1), old[4], old[5], asked), requests.single().messages, name)

            val messages = resume(decision)

            val kept = listOf(asked, booking, Message.ToolOutput("c1", "booked", toolName = "create_booking"))
            assertEquals(listOf(summary(2)) + kept, requests.last().messages, name)
            assertEquals(listOf(summary(2)) + kept + Message.Assistant("done"), messages, name)
            assertEquals(listOf("hotel-1"), booked, name)
        }
    }

    @Test
    fun `a turn whose process stopped after a summary goes on and repeats no write`(): Unit = runBlocking {
        onEachStore {
            val note = call("c1", "note")
            supervisorScope {
                lateinit var process: Job
                val model = model(reply(note)) { process.cancel(); throw CancellationException("stopped") }
                val turn = async(start = CoroutineStart.LAZY) { start(model) }
                process = turn
                assertFailsWith<CancellationException>(name) { turn.await() }
            }
            val sent = requests.last().messages

            val messages = resume()

            assertEquals(sent, requests.last().messages, name)
            val kept = listOf(asked, note, Message.ToolOutput("c1", "noted", toolName = "note"))
            assertEquals(listOf(summary(2)) + kept + Message.Assistant("done"), messages, name)
            assertEquals(listOf("note hotel-1"), booked, name)
        }
    }

    @Test
    fun `a turn summarized twice around a rejected answer saves neither the answer nor its feedback`(): Unit = runBlocking {
        onEachStore {
            val search = call("c1", "find_hotels")
            val booking = call("c2", "create_booking")
            val decision = approve(start(model(reply(draft), reply(search), reply(booking))))
            val searched = listOf(search, Message.ToolOutput("c1", "hotel-1", toolName = "find_hotels"))
            assertEquals(2, summarized.size, name)
            assertEquals(listOf(summary(2), asked, draft, feedback) + searched, requests.last().messages, name)

            val messages = resume(decision)

            val wrote = searched + booking + Message.ToolOutput("c2", "booked", toolName = "create_booking")
            assertEquals(listOf(summary(3), asked, draft, feedback) + wrote, requests.last().messages, name)
            assertEquals(listOf(summary(3), asked) + wrote + Message.Assistant("done"), messages, name)
            assertFalse(summarized.any { draft.text in it.messages.toString() || feedback.text in it.messages.toString() }, name)
            assertEquals(listOf("hotel-1"), booked, name)
        }
    }
}

@Serializable
private data class SummarizedSearch(val city: String)

@Serializable
private data class SummarizedBooking(val hotel: String)
