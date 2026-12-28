@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A write tool whose handler runs another agent: what that agent's writes did counts for the tool's own outcome. */
class WriteThatRunsAnAgentTest {
    @Serializable
    private data class Order(val id: String)

    private val order = buildJsonObject { put("id", "order-7") }
    private val store = InMemoryExecutionStore()

    /** The key of every charge that took effect. */
    private val charged = CopyOnWriteArrayList<String>()

    /** How often the outer handler ran. */
    private val attempts = CopyOnWriteArrayList<Int>()

    /** What the error hook was told, for a developer and not for the model. */
    private val reported = CopyOnWriteArrayList<String>()

    /** An agent that charges, then calls "check", then answers. */
    private fun billing(
        loseAnswer: Boolean = false,
        declaredKey: Boolean = true,
        calls: List<String> = listOf("charge", "check"),
        beforeCharge: suspend () -> Unit = {},
        check: suspend () -> String = { "checked" },
    ) = createAgent {
        model = FakeModel { request ->
            val done = request.messages.count { it is Message.ToolOutput }
            ModelResponse(
                if (done < calls.size) Message.Assistant("", listOf(ToolCall("c$done", calls[done], order))) else Message.Assistant("billed"),
            )
        }
        maxRetries = 0
        throwOnToolError = !loseAnswer
        tools {
            val charge: suspend (Order, Unit, String) -> String = { _, _, key ->
                beforeCharge()
                charged += key
                if (loseAnswer) throw SocketTimeoutException("Read timed out")
                "charged"
            }
            if (declaredKey) {
                writeTool<Order>(
                    "charge", "Charges an order.", allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "charge:${input.id}" }, handler = charge,
                )
            } else {
                writeTool<Order>(
                    "charge", "Charges an order.", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite, handler = charge,
                )
            }
            readTool<Order>("check", "Checks an order.") { _ -> check() }
        }
    }

    /** An agent whose write "settle" runs [handler]. */
    private fun settling(retry: ToolRetryPolicy = ToolRetryPolicy.Never, saved: ExecutionStore? = null, handler: suspend () -> String) = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall("settle", order), FakeStep.reply("done"))
        maxRetries = 0
        executionStore = saved
        onToolError = { _, error -> reported += error.message.orEmpty() }
        tools {
            writeTool<Order>(
                "settle", "Settles an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "settle:${input.id}" },
                retry = retry,
            ) { _, _, _ ->
                attempts += attempts.size
                handler()
            }
        }
    }

    private suspend fun ended(agent: SimpleAgent): AgentEvent.ToolFinished =
        agent.stream("Settle").toList().filterIsInstance<AgentEvent.ToolFinished>().single()

    private fun assertUnknown(finished: AgentEvent.ToolFinished) {
        assertEquals(ToolCallOutcome.Unknown, finished.outcome, finished.result)
        assertEquals(TOLD_UNKNOWN, finished.result)
        assertTrue("settle:order-7" in reported.last(), reported.toString())
    }

    @Test
    fun `a write inside that ended unknown makes the tool's own outcome unknown though its handler returned`() = runBlocking {
        val inner = billing(loseAnswer = true)

        val finished = ended(settling { inner.invoke("Bill").text })

        assertUnknown(finished)
        assertTrue("'charge'" in reported.last() && "charge:order-7" in reported.last(), reported.toString())
        val thrown = runCatching { settling(saved = store) { inner.invoke("Bill").text }.start("Settle", "r1", owner = null) }.exceptionOrNull()
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(thrown).reason)
        assertEquals(StepKey("tool-call:0:0", 0), store.loadRun("r1")!!.outcomeUnknown.single().step)
    }

    @Test
    fun `a failure that says nothing took effect is not believed after a write inside landed`() = runBlocking {
        val failures = mapOf<String, () -> Nothing>(
            "refused" to { throw ToolException("check", "The order is closed.") },
            "denied" to { throw ToolDeniedException("check", "not yours") },
            "misconfigured" to { throw KaitConfigurationException("KAIT-E119", "The request was changed.") },
        )
        for ((name, fail) in failures) {
            charged.clear()
            val inner = billing()
            val thrown = runCatching {
                createThrowing {
                    inner.invoke("Bill")
                    fail()
                }.invoke("Settle")
            }.exceptionOrNull()

            assertIs<UnknownToolOutcomeException>(thrown, "$name: $thrown")
            assertEquals("settle:order-7", thrown.intentId, name)
            assertEquals(listOf("charge:order-7"), charged, name)
        }
        assertUnknown(ended(settling { billing(check = { throw ToolException("check", "The order is closed.") }).invoke("Bill").text }))
    }

    private fun createThrowing(handler: suspend () -> String) = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall("settle", order), FakeStep.reply("done"))
        throwOnToolError = true
        tools {
            writeTool<Order>(
                "settle", "Settles an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "settle:${input.id}" },
            ) { _, _, _ -> handler() }
        }
    }

    @Test
    fun `a tool is not run again after a write inside landed under a key its next attempt would not send`() = runBlocking {
        val twice = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)
        val finished = ended(settling(twice) { billing(declaredKey = false, check = { throw SocketTimeoutException("down") }).invoke("Bill").text })

        assertEquals(1, charged.size, charged.toString())
        assertEquals(1, attempts.size)
        assertUnknown(finished)
    }

    @Test
    fun `a tool is not run again after a write inside ended unknown`() = runBlocking {
        val twice = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)
        val finished = ended(
            settling(twice) {
                billing(loseAnswer = true).invoke("Bill")
                throw SocketTimeoutException("down")
            },
        )

        assertEquals(1, attempts.size)
        assertUnknown(finished)
    }

    @Test
    fun `a tool is run again after a write inside landed under a key of its own`() = runBlocking {
        val twice = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)
        val finished = ended(
            settling(twice) {
                billing(check = { if (attempts.size == 1) throw SocketTimeoutException("down") else "checked" }).invoke("Bill").text
            },
        )

        assertEquals(listOf("charge:order-7", "charge:order-7"), charged)
        assertEquals(ToolCallOutcome.Completed, finished.outcome, finished.result)
    }

    @Test
    fun `a refusal with no write inside stays a definite failure, and a write inside that landed leaves the tool completed`() = runBlocking {
        val refusing = billing(calls = listOf("check"), check = { throw ToolException("check", "The order is closed.") })

        assertEquals(ToolCallOutcome.Failed, ended(settling { refusing.invoke("Bill").text }).outcome)
        assertEquals(emptyList(), charged)
        assertEquals(ToolCallOutcome.Completed, ended(settling { billing().invoke("Bill").text }).outcome)
        assertEquals(1, charged.size)
    }

    /** Blocks past the cancellation of the calling coroutine, as a driver that takes no interruption does. */
    private suspend fun blockPastCancellation() {
        val job = currentCoroutineContext().job
        while (job.isActive) Thread.sleep(1)
        Thread.sleep(50)
    }

    @Test
    fun `a write inside a stream the handler cut off is known to the tool though it completed after the limit`() = runBlocking(Dispatchers.Default) {
        val twice = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)
        val failures = mapOf<String, () -> Nothing>(
            "refused" to { throw ToolException("settle", "The bill took too long.") },
            "transient" to { throw SocketTimeoutException("no bill in time") },
        )
        for ((name, fail) in failures) {
            charged.clear()
            attempts.clear()
            val inner = billing(declaredKey = false, beforeCharge = ::blockPastCancellation)

            val finished = ended(
                settling(twice) {
                    withTimeoutOrNull(100.milliseconds) { inner.stream("Bill").collect {} } ?: fail()
                    "settled"
                },
            )

            assertUnknown(finished)
            assertEquals(1, charged.size, name)
            assertEquals(1, attempts.size, name)
        }
    }

    @Test
    fun `a durable step inside that stays started makes the tool's own outcome unknown`() = runBlocking {
        val inner = billing()
        val finished = ended(
            settling {
                inner.runScope(store, "inner") {
                    runCatching { durableStep<String>("ship", 1, boundTo = "order-7") { throw SocketTimeoutException("Read timed out") } }
                        .getOrDefault("not confirmed")
                }
            },
        )

        assertUnknown(finished)
        assertTrue("'ship'" in reported.last(), reported.toString())
    }
}
