@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.released

import dev.ryvn.kait.Agent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.ChatRequest
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.openai.OpenAiChatModel
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.ExecutionStoreContract
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.sqlite.SQLiteDataSource
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.time.Clock
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** What a user compiled against the released version, run on this build without being compiled again. */
class CompiledConsumerTest {

    @Test
    fun `every module comes from this build`() {
        val root = File("../..").canonicalFile
        val oneClassPerModule = listOf(
            Agent::class, InMemoryExecutionStore::class, AgentListener::class, OpenAiChatModel::class, ChatRequest::class,
            FakeModel::class, JdbcExecutionStore::class,
        )
        for (type in oneClassPerModule) {
            val jar = File(type.java.protectionDomain.codeSource.location.toURI())
            assertTrue(jar.startsWith(root), "${type.simpleName} comes from $jar")
        }
    }

    @Test
    fun `a turn pauses and goes on with the user's own model, stores, middleware and listener`() = runTest {
        val told = mutableListOf<String>()
        val scripted = FakeModel.ofSteps(
            FakeStep.toolCall("pay", buildJsonObject { put("amount", 900) }),
            FakeStep.reply("Paid."),
        )
        val agent = createAgent<String> {
            model = OwnModel(scripted)
            maxRetries = 0
            executionStore = OwnStore(InMemoryExecutionStore())
            checkpointer = ConversationStoreCheckpointer(StoppingConversations(InMemoryConversationStore(), Stops({ null }) {}))
            middleware {
                use(OwnMiddleware(told))
                use(listenerMiddleware(OwnListener(told)))
            }
            tools {
                writeTool<Amount>(
                    "pay", "Pay an amount",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { amount, runId -> "$runId:${amount.amount}" },
                    approval = requireApproval(
                        principal = { _, principal -> principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { amount, _ -> "${amount.amount}" },
                        approvers = { _, _ -> true },
                        expiresIn = 1.hours,
                    ),
                ) { amount, _, _ -> "paid ${amount.amount}" }
            }
        }
        val owner = TurnOwner(principal = "alice", tenant = "acme")

        val waiting = assertIs<Turn.AwaitingApproval>(agent.start("Pay 900", "alice", "run-1", "conversation-1", owner))
        val done = agent.resume("run-1", "alice", owner, ApprovalDecision.approve(waiting.approvals.single().approvalId, by = "bob"))

        assertEquals("Paid.", assertIs<Turn.Completed>(done).result.text)
        assertEquals("paid 900", scripted.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertEquals(
            setOf(
                "beforeAgent", "beforeModel", "wrapModelCall", "afterModel", "wrapToolCall", "afterAgent",
                "onRunStart", "onModelCall", "onToolCall", "onRunEnd",
            ),
            told.toSet(),
        )
    }

    @Test
    fun `an agent with a store compiled against the released version is built, and its first file is refused with the line to add`() {
        // The function this build asks for an agent's file store. The released version has none, so it is found by name.
        val fileStoreOf = Class.forName("dev.ryvn.kait.core.FileStoresKt").getMethod("fileStoreOf", Agent::class.java)
        val own = createAgent<String> {
            model = FakeModel.scripted("done")
            executionStore = OwnStore(InMemoryExecutionStore())
        }
        val inMemory = createAgent<String> {
            model = FakeModel.scripted("done")
            executionStore = InMemoryExecutionStore()
        }

        val refused = assertFailsWith<InvocationTargetException> { fileStoreOf.invoke(null, own) }.targetException

        assertEquals("KAIT-E247", assertIs<KaitException>(refused).code)
        assertTrue("fileStore = " in refused.message.orEmpty() && "OwnStore" in refused.message.orEmpty(), refused.message)
        assertTrue(fileStoreOf.invoke(null, inMemory) != null, "the in-memory store made with the released constructor has a file store")
    }

    @Test
    fun `a store compiled against the released version says that it does not count toward limits with the line to add`() {
        // What this build asks a store before a call of a tool with a limit starts. The released version has no such function.
        val limitTotal = ExecutionStore::class.java.getMethod("limitTotal", String::class.java, Continuation::class.java)
        val nobody = Continuation<Any?>(EmptyCoroutineContext) { }

        val refused = assertFailsWith<InvocationTargetException> { limitTotal.invoke(OwnStore(InMemoryExecutionStore()), "refunds", nobody) }.targetException

        assertEquals("KAIT-E249", assertIs<KaitException>(refused).code)
        assertTrue("limitTotal(key: String) = inner.limitTotal(key)" in refused.message.orEmpty(), refused.message)
    }
}

/** The released contract of a store, on a user's own store. */
class OwnStoreContractTest : ExecutionStoreContract() {
    override fun createStore(clock: Clock): ExecutionStore = OwnStore(InMemoryExecutionStore(clock = clock))
}

/** The released contract of a store, on the SQLite store a user made with the released constructor and `createSchema`. */
class SqliteStoreContractTest : ExecutionStoreContract() {
    private val directory: File = Files.createTempDirectory("kait-compiled-consumer").toFile()

    override fun createStore(clock: Clock): ExecutionStore = open(clock).also { runBlocking { it.createSchema() } }

    override fun openSameStorage(clock: Clock): ExecutionStore = open(clock)

    override fun disposeStore() {
        directory.deleteRecursively()
    }

    private fun open(clock: Clock) = JdbcExecutionStore(
        SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "execution.db").path}" }, JdbcDialect.Sqlite, clock = clock,
    )
}

@Serializable
internal class Amount(val amount: Int)

/** Has the methods [ExecutionStore] had in the released version and no other. */
private class OwnStore(store: ExecutionStore) : ExecutionStore by store

private class OwnModel(private val model: ChatModel) : ChatModel by model

private class OwnListener(private val told: MutableList<String>) : AgentListener<String> {
    override suspend fun onRunStart(context: String) = tell("onRunStart")

    override suspend fun onModelCall(call: ModelCallRecord, context: String) = tell("onModelCall")

    override suspend fun onToolCall(call: ToolCallRecord, context: String) = tell("onToolCall")

    override suspend fun onRunEnd(run: RunSummary, context: String) = tell("onRunEnd")

    private fun tell(what: String) {
        told += what
    }
}

private class OwnMiddleware(private val told: MutableList<String>) : AgentMiddleware<String> {
    override val middlewareName: String = "own"
    override val tools: List<Tool> = emptyList()

    override suspend fun beforeAgent(state: AgentState, context: String): AgentState = state.also { told += "beforeAgent" }

    override suspend fun beforeModel(state: AgentState, context: String): AgentState = state.also { told += "beforeModel" }

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: String,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse = handler(request).also { told += "wrapModelCall" }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: String,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult = handler(request).also { told += "wrapToolCall" }

    override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: String) {
        told += "onToolRejected"
    }

    override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: String): AgentState =
        state.also { told += "afterModel" }

    override suspend fun afterAgent(state: AgentState, end: RunEnd, context: String): AgentState = state.also { told += "afterAgent" }
}
