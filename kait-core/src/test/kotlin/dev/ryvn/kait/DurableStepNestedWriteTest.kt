@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class NestedCharge(val account: String, val cents: Int)

@Serializable
private data class ChargeReceipt(val status: String)

class DurableStepNestedWriteTest {
    private val remote = CopyOnWriteArrayList<String>()
    private val pay = StepKey("pay", 1)
    private val chargeArgs = buildJsonObject {
        put("account", "acme")
        put("cents", 1_000)
    }
    private val charge = ToolCall("call_1", "charge", chargeArgs)

    private fun payments(model: FakeModel, throwOnToolError: Boolean = false) = createAgent {
        this.model = model
        maxRetries = 0
        this.throwOnToolError = throwOnToolError
        tools {
            writeTool<NestedCharge>(
                "charge", "Charge an account",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
            ) { _, _, key ->
                remote += key
                throw IOException("read timed out after the provider committed the charge")
            }
        }
    }

    private fun chargeThenReply(text: String = "I could not confirm the charge.") =
        FakeModel.ofSteps(FakeStep.toolCall("charge", chargeArgs), FakeStep.reply(text))

    private suspend fun assertLeftStarted(store: InMemoryExecutionStore, runId: String, thrown: UnknownToolOutcomeException) {
        assertEquals("KAIT-E123", thrown.code)
        assertEquals("charge:acme:1000", thrown.intentId)
        val stored = store.loadRun(runId)!!
        assertIs<StepRecord.Started>(stored.stepRecord(pay))
        assertEquals(listOf(pay), stored.outcomeUnknown.map { it.step })
    }

    @Test
    fun `an unknown write inside a nested invoke keeps the durable step started`() = runTest {
        val model = chargeThenReply()
        val agent = payments(model)
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-s1") {
                durableStep<String>("pay", 1, boundTo = "order-1") { agent.invoke("Charge acme 10 USD").text }
            }
        }

        assertLeftStarted(store, "run-s1", thrown)
        assertEquals(listOf("charge:acme:1000"), remote.toList())
        val requests = model.requests.size
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "run-s1") {
                durableStep<String>("pay", 1, boundTo = "order-1") { error("must not run again") }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(1, remote.size)
        assertEquals(requests, model.requests.size)
    }

    @Test
    fun `an unknown write the block catches from a nested invoke with throwOnToolError keeps the step started`() = runTest {
        val agent = payments(chargeThenReply(), throwOnToolError = true)
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-caught") {
                durableStep<String>("pay", 1, boundTo = "order-1") {
                    try {
                        agent.invoke("Charge acme 10 USD").text
                    } catch (e: UnknownToolOutcomeException) {
                        "charge not confirmed"
                    }
                }
            }
        }

        assertLeftStarted(store, "run-caught", thrown)
        assertEquals(1, remote.size)
    }

    @Test
    fun `an unknown write inside a nested stream keeps the durable step started`() = runTest {
        val agent = payments(chargeThenReply())
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-stream") {
                durableStep<String>("pay", 1, boundTo = "order-1") {
                    agent.stream("Charge acme 10 USD").toList().filterIsInstance<AgentEvent.Completed>().single().text
                }
            }
        }

        assertLeftStarted(store, "run-stream", thrown)
    }

    @Test
    fun `an unknown write inside a nested structured invoke keeps the durable step started`() = runTest {
        val agent = payments(chargeThenReply("""{"status":"unconfirmed"}"""))
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-structured") {
                durableStep<String>("pay", 1, boundTo = "order-1") { agent.invoke<ChargeReceipt>("Charge acme 10 USD").status }
            }
        }

        assertLeftStarted(store, "run-structured", thrown)
    }

    @Test
    fun `an unknown write through a nested run scope's tool port keeps the durable step started`() = runTest {
        val agent = payments(FakeModel.scripted("unused"))
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-nested-scope") {
                durableStep<String>("pay", 1, boundTo = "order-1") {
                    agent.runScope { tools.call(charge, 0, 0).text }
                }
            }
        }

        assertLeftStarted(store, "run-nested-scope", thrown)
    }

    @Test
    fun `an unknown write in a nested durable step the block catches keeps the enclosing step started`() = runTest {
        val agent = payments(FakeModel.scripted("unused"))
        val store = InMemoryExecutionStore()
        val innerStore = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-outer") {
                durableStep<String>("pay", 1, boundTo = "order-1") {
                    try {
                        agent.runScope(innerStore, "run-inner") {
                            durableStep<String>("charge", 1, boundTo = "order-1") { tools.call(charge, 0, 0).text }
                        }
                    } catch (e: UnknownToolOutcomeException) {
                        "inner step not confirmed"
                    }
                }
            }
        }

        assertLeftStarted(store, "run-outer", thrown)
        assertIs<StepRecord.Started>(innerStore.loadRun("run-inner")!!.stepRecord(StepKey("charge", 1)))
    }

    @Test
    fun `an unknown write in a parallel child coroutine of the block keeps the durable step started`() = runTest {
        val agent = payments(chargeThenReply())
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-parallel") {
                durableStep<List<String>>("pay", 1, boundTo = "order-1") {
                    coroutineScope {
                        listOf(async { agent.invoke("Charge acme 10 USD").text }, async { "quote" }).awaitAll()
                    }
                }
            }
        }

        assertLeftStarted(store, "run-parallel", thrown)
    }

    @Test
    fun `a nested retried write ending in ToolException after a possible effect keeps the durable step started`() = runTest {
        val agent = createAgent {
            model = chargeThenReply()
            maxRetries = 0
            tools {
                writeTool<NestedCharge>(
                    "charge", "Charge an account",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 2),
                ) { _, _, key ->
                    remote += key
                    if (remote.size == 1) throw IOException("read timed out after the provider committed the charge")
                    throw ToolException("charge", "rate limited; this request was not applied")
                }
            }
        }
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-retried") {
                durableStep<String>("pay", 1, boundTo = "order-1") { agent.invoke("Charge acme 10 USD").text }
            }
        }

        assertLeftStarted(store, "run-retried", thrown)
        assertEquals(2, remote.size)
    }

    @Test
    fun `a nested write that failed with ToolException lets the durable step complete`() = runTest {
        val agent = createAgent {
            model = chargeThenReply("The charge was declined.")
            maxRetries = 0
            tools {
                writeTool<NestedCharge>(
                    "charge", "Charge an account",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
                ) { _, _, _ -> throw ToolException("charge", "card declined; nothing was charged") }
            }
        }
        val store = InMemoryExecutionStore()

        val text = agent.runScope(store, "run-declined") {
            durableStep<String>("pay", 1, boundTo = "order-1") { agent.invoke("Charge acme 10 USD").text }
        }

        assertEquals("The charge was declined.", text)
        assertIs<StepRecord.Completed>(store.loadRun("run-declined")!!.stepRecord(pay))
    }

    @Test
    fun `a write in a coroutine that does not inherit the block's context is not seen by the durable step`() {
        val agent = payments(chargeThenReply())
        val store = InMemoryExecutionStore()

        val text = runBlocking {
            agent.runScope(store, "run-detached") {
                durableStep<String>("pay", 1, boundTo = "order-1") {
                    CoroutineScope(Dispatchers.Default).async { agent.invoke("Charge acme 10 USD").text }.await()
                }
            }
        }

        assertEquals("I could not confirm the charge.", text)
        assertEquals(listOf("charge:acme:1000"), remote.toList())
        assertIs<StepRecord.Completed>(runBlocking { store.loadRun("run-detached") }!!.stepRecord(pay))
    }

    @Test
    fun `a completed step that ran a nested invoke makes no model call on resume`() = runTest {
        val model = FakeModel.scripted("quoted 10 USD")
        val agent = createAgent { this.model = model }
        val store = InMemoryExecutionStore()
        val first = agent.runScope(store, "run-quote") {
            durableStep<String>("quote", 1, boundTo = "order-1") { agent.invoke("Quote order 1").text }
        }

        val resumed = agent.runScope(store, "run-quote") {
            durableStep<String>("quote", 1, boundTo = "order-1") { agent.invoke("Quote order 1").text }
        }

        assertEquals("quoted 10 USD", first)
        assertEquals(first, resumed)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a nested NewWrite write runs under the nested run's id, which the step record does not keep`() = runTest {
        val keys = CopyOnWriteArrayList<String>()
        val agent = createAgent {
            model = chargeThenReply()
            maxRetries = 0
            tools {
                writeTool<NestedCharge>(
                    "charge", "Charge an account",
                    allow = { _, _ -> ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                ) { _, _, key ->
                    keys += key
                    throw IOException("read timed out after the provider committed the charge")
                }
            }
        }
        val store = InMemoryExecutionStore()

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-repeat") {
                durableStep<String>("pay", 1, boundTo = "order-1") { agent.invoke("Charge acme 10 USD").text }
            }
        }

        val key = keys.single()
        assertEquals(key, thrown.intentId)
        assertTrue(key.endsWith(":0:0"), key)
        assertFalse(key.startsWith("run-repeat"), key)
        assertFalse("pay@1" in key, key)
        val record = store.loadRun("run-repeat")!!.stepRecord(pay)
        assertIs<StepRecord.Started>(record)
        assertFalse(key in record.intent.toString(), record.intent.toString())
    }

    @Test
    fun `a failed step that ran a nested invoke makes no model call on resume`() = runTest {
        val model = FakeModel.scripted("quoted 10 USD")
        val agent = createAgent { this.model = model }
        val store = InMemoryExecutionStore()
        assertFailsWith<ToolException> {
            agent.runScope(store, "run-quote-failed") {
                durableStep<String>("quote", 1, boundTo = "order-1") {
                    agent.invoke("Quote order 1")
                    throw ToolException("quote", "quote rejected by the block")
                }
            }
        }

        assertFailsWith<DurableStepFailedException> {
            agent.runScope(store, "run-quote-failed") {
                durableStep<String>("quote", 1, boundTo = "order-1") { agent.invoke("Quote order 1").text }
            }
        }

        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a transient failure thrown by the block leaves the durable step started until it is reconciled`() = runTest {
        val agent = payments(FakeModel.scripted("unused"))
        val store = InMemoryExecutionStore()
        var attempts = 0
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-s1b") {
                durableStep<String>("quote", 1, boundTo = "order-1") {
                    attempts++
                    throw SocketTimeoutException("connect timed out")
                }
            }
        }
        assertIs<SocketTimeoutException>(unknown.cause)
        assertIs<StepRecord.Started>(store.loadRun("run-s1b")!!.stepRecord(StepKey("quote", 1)))

        val resumed = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "run-s1b") {
                durableStep<String>("quote", 1, boundTo = "order-1") {
                    attempts++
                    "quote-ok"
                }
            }
        }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(1, attempts)
    }

    @Test
    fun `a failure that says nothing took effect fails the durable step for good`() = runTest {
        val agent = payments(FakeModel.scripted("unused"))
        val store = InMemoryExecutionStore()
        var attempts = 0
        assertFailsWith<ToolException> {
            agent.runScope(store, "run-s1c") {
                durableStep<String>("quote", 1, boundTo = "order-1") {
                    attempts++
                    throw ToolException("quote", "the carrier does not quote this order")
                }
            }
        }
        assertIs<StepRecord.Failed>(store.loadRun("run-s1c")!!.stepRecord(StepKey("quote", 1)))

        val resumed = assertFailsWith<DurableStepFailedException> {
            agent.runScope(store, "run-s1c") {
                durableStep<String>("quote", 1, boundTo = "order-1") {
                    attempts++
                    "quote-ok"
                }
            }
        }

        assertEquals("KAIT-E127", resumed.code)
        assertEquals(1, attempts)
    }
}
