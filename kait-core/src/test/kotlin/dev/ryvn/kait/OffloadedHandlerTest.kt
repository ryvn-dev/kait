@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * A middleware calls its handler from a scope of its own, such as a pool: the run's budget, limits, leases and records
 * hold there as they do in the run's own coroutines, and those of a run the scope was made in do not.
 */
class OffloadedHandlerTest {
    @Serializable
    private data class Payment(val order: String)

    private val pool = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val requests = AtomicInteger()
    private val ranIn = CopyOnWriteArrayList<CoroutineContext>()

    @AfterEach
    fun stop() = pool.cancel()

    private class Offloading<C>(private val scope: () -> CoroutineScope) : AgentMiddleware<C> {
        override suspend fun wrapModelCall(
            request: ModelRequest,
            context: C,
            handler: suspend (ModelRequest) -> ModelResponse,
        ): ModelResponse = scope().async { handler(request) }.await()

        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: C,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = scope().async { handler(request) }.await()
    }

    /** Pays once and then answers; each reply costs 12 tokens. */
    private fun agent(scope: () -> CoroutineScope = { pool }, configure: AgentBuilder<Unit>.() -> Unit = {}) = createAgent {
        model = FakeModel { request ->
            requests.incrementAndGet()
            if (request.messages.none { it is Message.ToolOutput }) {
                callsWithUsage(Usage(8, 4), ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))
            } else {
                ModelResponse(Message.Assistant("done"), Usage(8, 4))
            }
        }
        maxRetries = 0
        middleware { use(Offloading<Unit>(scope)) }
        configure()
        tools {
            writeTool<Payment>(
                "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
            ) { _, _, _ ->
                ranIn += currentCoroutineContext()
                "paid"
            }
        }
    }

    @Test
    fun `the caller is told of a write that ran in another scope`() = runBlocking {
        val called = CopyOnWriteArrayList<String>()

        withContext(WriteCallRecorder { _, key -> called += key }) { agent().invoke("Pay") }

        assertEquals(listOf("pay:order-7"), called)
    }

    @Test
    fun `a budget and the provider attempt limit hold for a model called from another scope`() = runBlocking {
        assertIs<BudgetExceededException>(runCatching { withBudget(maxTokens = 10) { agent().invoke("Pay") } }.exceptionOrNull())
        assertEquals(1, requests.getAndSet(0))

        assertIs<LimitExceededException>(runCatching { agent { maxProviderAttempts = 1 }.invoke("Pay") }.exceptionOrNull())
        assertEquals(1, requests.get())
    }

    @Test
    fun `a stream that sent text is not asked again after its model was called from another scope`() = runBlocking {
        val streaming = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse = error("streamed only")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                requests.incrementAndGet()
                emit(ModelChunk("Hel"))
                throw ProviderException(503, "overloaded")
            }
        }
        val answering = createAgent {
            model = streaming
            middleware {
                use(Offloading<Unit> { pool })
                use(retryMiddleware(maxRetries = 2, initialBackoff = 1.milliseconds))
            }
        }
        val text = StringBuilder()

        val thrown = runCatching { answering.stream("Hi").collect { if (it is AgentEvent.Token) text.append(it.text) } }.exceptionOrNull()

        assertIs<ProviderException>(thrown)
        assertEquals("Hel", text.toString())
        assertEquals(1, requests.get())
    }

    @Test
    fun `a scope made in another run gives the handler nothing of that run`() = runBlocking {
        val made = CompletableDeferred<CoroutineScope>()
        val otherCalls = CopyOnWriteArrayList<String>()
        val other = createAgent {
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) {
                    callsWithUsage(Usage(1, 1), ToolCall("c0", "open_pool", buildJsonObject { put("order", "none") }))
                } else {
                    ModelResponse(Message.Assistant("opened"), Usage(1, 1))
                }
            }
            tools {
                readTool<Payment>("open_pool", "Opens a pool.") {
                    made.complete(CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob() + Dispatchers.Default))
                    "opened"
                }
            }
        }
        withContext(WriteCallRecorder { _, key -> otherCalls += key }) { withBudget(maxTokens = 15) { other.invoke("Open") } }
        val foreign = made.await()

        val result = agent({ foreign }).invoke("Pay")
        foreign.cancel()

        assertEquals("done", result.text)
        assertEquals(2, requests.get())
        assertEquals(2, result.providerAttempts)
        assertEquals(result.runId, ranIn.single()[KaitRun]!!.runId)
        assertEquals(emptyList(), otherCalls)
    }

    @Test
    fun `what a middleware put in its own scope stays for its handler`() = runBlocking {
        val traced = CoroutineScope(pool.coroutineContext + CoroutineName("pool"))

        withContext(CoroutineName("caller")) { agent({ traced }).invoke("Pay") }

        assertEquals("pool", ranIn.single()[CoroutineName]!!.name)
    }

    @Test
    fun `a delegation from another scope runs under the leases of its turn`() = runBlocking {
        val store = InMemoryExecutionStore()
        val shop = Shop()
        val parent = shop.parent(store, shop.child(store), configure = { middleware { use(Offloading<Customer> { pool }) } })

        val turn = parent.start("Buy a lamp", Customer("alice"), "r1", owner = aliceOwner)

        assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(turn).result.text)
        assertEquals(listOf("lamp"), shop.reserved)
    }

    @Test
    fun `a delegation left running keeps its turn open, and a resume reads what the child did`() = runBlocking {
        val store = InMemoryExecutionStore()
        val ends = mapOf<String, () -> ToolResult>(
            "returned" to { ToolResult("p1", "queued") },
            "threw" to { throw IllegalStateException("the audit log is down") },
        )
        for ((name, end) in ends) {
            val shop = Shop()
            val entered = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            shop.onReserve = {
                entered.complete(Unit)
                finish.await()
            }
            var left: Deferred<ToolResult>? = null
            val leaving = object : AgentMiddleware<Customer> {
                override suspend fun wrapToolCall(
                    request: ToolCallRequest,
                    context: Customer,
                    handler: suspend (ToolCallRequest) -> ToolResult,
                ): ToolResult {
                    left = pool.async { handler(request) }
                    entered.await()
                    return end()
                }
            }
            val alice = Customer("alice")
            val parent = shop.parent(store, shop.child(store), configure = { middleware { use(leaving) } })

            val thrown = runCatching { parent.start("Buy a lamp", alice, name, owner = aliceOwner) }.exceptionOrNull()

            assertIs<UnknownToolOutcomeException>(thrown, "$name: $thrown")
            assertEquals(RunStatus.Running, store.loadRun(name)!!.run.status, name)
            assertEquals(1, shop.parentRequests.get(), name)
            finish.complete(Unit)
            left!!.join()
            val resumed = shop.parent(store, shop.child(store)).resume(name, alice, aliceOwner)
            assertEquals("parent got: reserved the lamp", assertIs<Turn.Completed>(resumed, name).result.text, name)
            assertEquals(listOf("lamp"), shop.reserved, name)
        }
    }
}
