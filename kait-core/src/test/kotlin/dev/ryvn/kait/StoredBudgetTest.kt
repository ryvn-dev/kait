@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.retryMiddleware
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** `budgetMiddleware(maxTokens, key)`: which attempts count toward the stored total, and which call it stops. */
class StoredBudgetTest {
    private val store = InMemoryExecutionStore()
    private val asked = AtomicInteger()

    @Volatile
    private var day = "monday"

    /** Answers attempt n, from 0, with [answer] of n; a plain answer reports 10 tokens in and 5 out. */
    private fun model(answer: suspend (Int) -> ModelResponse = { answered() }): ChatModel = object : ChatModel {
        override suspend fun complete(request: ModelRequest): ModelResponse = answer(asked.getAndIncrement())
        override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
            val whole = answer(asked.getAndIncrement())
            emit(ModelChunk(whole.message.text, whole.message.toolCalls, usage = whole.usage, finishReason = whole.finishReason))
        }
    }

    private fun answered(usage: Usage? = Usage(10, 5)) = ModelResponse(Message.Assistant("done"), usage)

    private fun agent(
        max: Long = 30,
        model: ChatModel = model(),
        store: ExecutionStore? = this.store,
        settings: AgentBuilder<Customer>.() -> Unit = {},
    ): Agent<Customer> = createAgent<Customer> {
        this.model = model
        maxRetries = 0
        executionStore = store
        middleware { use(budgetMiddleware(maxTokens = max, key = { customer -> "tokens/${customer.principal}/$day" })) }
        settings()
    }

    private suspend fun used(key: String = "tokens/alice/$day"): Long = store.limitTotal(key).used

    private val alice = Customer("alice")

    @Test
    fun `the tokens of every run add up and stop the next model call of any run with the key`() = runBlocking {
        agent().start("Hi", alice, "r1", owner = aliceOwner)
        assertEquals(15, used())
        agent().invoke("Hi", alice)
        assertEquals(30, used())

        val stopped = assertFailsWith<LimitExceededException> { agent().start("Hi", alice, "r3", owner = aliceOwner) }

        assertEquals("KAIT-E102", stopped.code)
        assertEquals(RunOutcome.BudgetExceeded, stopped.outcome)
        assertContains(stopped.message.orEmpty(), "limit 'budgetTotalTokens#1' used their 30 tokens")
        assertTrue("alice" !in stopped.message.orEmpty(), "a key may name a customer: ${stopped.message}")
        assertFailsWith<LimitExceededException> { agent().stream("Hi", alice).toList() }
        assertEquals(2, asked.get(), "the model was asked over a used total")
        assertEquals(30, used())
    }

    @Test
    fun `another key and another period have totals of their own`() = runBlocking {
        agent(max = 15).invoke("Hi", alice)
        agent(max = 15).invoke("Hi", Customer("bob"))
        day = "tuesday"
        agent(max = 15).invoke("Hi", alice)

        assertEquals(listOf(15L, 15L, 15L), listOf(used("tokens/alice/monday"), used("tokens/bob/monday"), used("tokens/alice/tuesday")))
        assertFailsWith<LimitExceededException> { agent(max = 15).invoke("Hi", alice) }
        Unit
    }

    @Test
    fun `a call that ends in the next period counts in the one it started in`() = runBlocking {
        agent(model = model { day = "tuesday"; answered() }).invoke("Hi", alice)

        assertEquals(15L to 0L, used("tokens/alice/monday") to used("tokens/alice/tuesday"))
    }

    @Test
    fun `each model call of a turn is checked, so a turn stops in its middle`() = runBlocking {
        val script = model { callsWithUsage(Usage(10, 5), search("s$it")) }
        val looping = agent(model = script) { tools { readTool<HotelSearch>("search_hotels", "Find hotels") { _ -> "none" } } }

        assertFailsWith<LimitExceededException> { looping.start("Hi", alice, "r1", owner = aliceOwner) }

        assertEquals(2, asked.get())
        assertEquals(30, used())
    }

    @Test
    fun `an attempt that failed counts what it is known to have used, and one the provider refused counts nothing`() = runBlocking {
        val retrying: AgentBuilder<Customer>.() -> Unit = {
            middleware { use(retryMiddleware(maxRetries = 2, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds)) }
        }
        agent(1_000, model { if (it == 0) throw RateLimitException(null, "slow down") else answered() }, settings = retrying).invoke("Hi", alice)
        assertEquals(15, used())

        asked.set(0)
        day = "tuesday"
        val slow = agent(1_000, model { if (it == 0) awaitCancellation() else answered() }) { retrying(); modelCallTimeout = 50.milliseconds }
        slow.invoke("x".repeat(400), alice)
        assertEquals(2, asked.get())
        assertEquals(100L + 15, used(), "400 characters sent are 100 tokens by the estimate")
    }

    @Test
    fun `a call without reported usage counts by the estimator`() = runBlocking {
        val counted = createAgent<Customer> {
            model = model { answered(usage = null) }
            executionStore = store
            middleware { use(budgetMiddleware(100, key = { "tokens" }, estimator = { messages -> 20 * messages.size })) }
        }

        counted.invoke("Hi", alice)

        assertEquals(40, used("tokens"))
    }

    @Test
    fun `a cancelled call counts what it was cut off at, and stays cancelled`() = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val call = async { agent(1_000, model { sent.complete(Unit); awaitCancellation() }).invoke("x".repeat(400), alice) }
        sent.await()
        call.cancel()

        assertFailsWith<CancellationException> { call.await() }
        assertEquals(100, used())
    }

    @Test
    fun `a call through the run and one on the port of a run scope count too`() = runBlocking {
        val inside = object : AgentMiddleware<Customer> {
            override suspend fun beforeAgent(state: AgentState, context: Customer): AgentState {
                (kotlinx.coroutines.currentCoroutineContext()[KaitRun])!!.callModel(ModelRequest(model(), listOf(Message.User("Sum up"))))
                return state
            }
        }
        agent(1_000) { middleware { use(inside) } }.invoke("Hi", alice)
        assertEquals(30, used())

        agent(1_000).runScope(alice) {
            model.complete(ModelPortRequest(listOf(Message.User("Hi"))))
            childScope { model.complete(ModelPortRequest(listOf(Message.User("Hi")))) }
        }
        assertEquals(60, used())
        assertFailsWith<LimitExceededException> {
            agent(60).runScope(alice) { model.complete(ModelPortRequest(listOf(Message.User("Hi")))) }
        }
        Unit
    }

    @Test
    fun `a child agent's calls count toward its parent's total, once when both have the key`() = runBlocking {
        val shop = Shop()
        val budget: AgentBuilder<Customer>.() -> Unit = { middleware { use(budgetMiddleware(1_000, key = { "tokens/parent" })) } }
        val own: AgentBuilder<Customer>.() -> Unit = { middleware { use(budgetMiddleware(1_000, key = { "tokens/child" })) } }

        shop.parent(store, shop.child(store, configure = own), configure = budget).start("Reserve", alice, "r1", owner = aliceOwner)
        assertEquals(2 * 11L + 2 * 7L, used("tokens/parent"))
        assertEquals(2 * 7L, used("tokens/child"))

        val same = InMemoryExecutionStore()
        shop.parent(same, shop.child(same, configure = budget), configure = budget).start("Reserve", alice, "r1", owner = aliceOwner)
        assertEquals(2 * 11L + 2 * 7L, same.limitTotal("tokens/parent").used)
    }

    @Test
    fun `a child agent is not asked once the total of its parent is used`() = runBlocking {
        val shop = Shop()
        val budget: AgentBuilder<Customer>.() -> Unit = { middleware { use(budgetMiddleware(11, key = { "tokens/parent" })) } }

        assertFailsWith<KaitException> {
            shop.parent(store, shop.child(store), configure = budget).start("Reserve", alice, "r1", owner = aliceOwner)
        }

        assertEquals(1 to 0, shop.parentRequests.get() to shop.childRequests.get())
    }

    @Test
    fun `a store that does not take the count fails the call and keeps the turn for a resume`() = runBlocking {
        val broken = object : RunLeases by store {
            override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal =
                if (amount > 0) throw IOException("the database is gone") else store.addToLimitTotal(key, amount)
        }

        assertFailsWith<IOException> { agent(store = broken).start("Hi", alice, "r1", owner = aliceOwner) }

        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
        assertIs<Turn.Completed>(agent().resume("r1", alice, aliceOwner))
        assertEquals(15, used())
    }

    @Test
    fun `a store that keeps no totals is refused before the model is asked`() = runBlocking {
        val old = object : ExecutionStore by store {
            override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal =
                throw KaitConfigurationException("KAIT-E249", "keeps no totals")
        }

        val refused = assertFailsWith<KaitConfigurationException> { agent(store = old).invoke("Hi", alice) }

        assertEquals("KAIT-E249", refused.code)
        assertEquals(0, asked.get())
    }

    @Test
    fun `an agent without a store and a maximum out of range are refused when the agent is built`() {
        val missing = assertFailsWith<KaitConfigurationException> { agent(store = null) }
        assertEquals("KAIT-E216", missing.code)
        assertContains(missing.message.orEmpty(), "executionStore = InMemoryExecutionStore()")
        for (max in listOf(0L, -1L, (1L shl 53) + 1)) {
            assertEquals("KAIT-E216", assertFailsWith<KaitConfigurationException> { agent(max = max) }.code)
        }
    }

    @Test
    fun `a key no store can keep is refused before the model is asked`() = runBlocking {
        for (key in listOf(" ", "k".repeat(513), "a\u0000b")) {
            val wrong = createAgent<Customer> {
                model = model()
                executionStore = store
                middleware { use(budgetMiddleware(maxTokens = 10, key = { key })) }
            }
            assertEquals("KAIT-E250", assertFailsWith<KaitConfigurationException> { wrong.invoke("Hi", alice) }.code)
        }
        assertEquals(0, asked.get())
    }

    @Test
    fun `calls in flight at the same time may each pass, and the total says what they used`() = runBlocking {
        val both = CompletableDeferred<Unit>()
        val waiting = AtomicInteger()
        val slow = agent(max = 10, model { if (waiting.incrementAndGet() == 2) both.complete(Unit); both.await(); answered() })

        listOf(async { slow.invoke("Hi", alice) }, async { slow.invoke("Hi", alice) }).forEach { it.await() }

        assertEquals(30, used())
        assertFailsWith<LimitExceededException> { slow.invoke("Hi", alice) }
        Unit
    }

    @Test
    fun `the manifest names the limit, what it counts over and its maximum`() {
        val twice = agent(max = 5_000_000_000) { middleware { use(budgetMiddleware(maxTokens = 7, key = { "all" })) } }

        val declared = twice.manifest().getValue("limits").jsonObject.getValue("declared").jsonArray.map { it as JsonObject }
            .filter { it["scope"] == JsonPrimitive("storedKey") }

        assertEquals(
            listOf("budgetTotalTokens#1" to 5_000_000_000, "budgetTotalTokens#2" to 7L),
            declared.map { (it.getValue("name") as JsonPrimitive).content to (it.getValue("max") as JsonPrimitive).content.toLong() },
        )
    }

    @Test
    fun `an attempt whose charge the store refused is not tried again`() = runBlocking {
        val charges = CopyOnWriteArrayList<Long>()
        val broken = object : RunLeases by store {
            override suspend fun addToLimitTotal(key: String, amount: Long): LimitTotal {
                if (amount == 0L) return store.addToLimitTotal(key, 0)
                charges += amount
                throw IOException("the database is gone")
            }
        }
        val retrying = agent(1_000, model { awaitCancellation() }, broken) {
            modelCallTimeout = 50.milliseconds
            middleware { use(retryMiddleware(maxRetries = 2, initialBackoff = 1.milliseconds, maxBackoff = 1.milliseconds)) }
        }

        val failure = assertFailsWith<IOException> { retrying.invoke("x".repeat(400), alice) }

        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { cause -> cause.suppressed.any { it is KaitTimeoutException } })
        assertEquals(1, asked.get())
        assertEquals(listOf(100L), charges)
    }
}
