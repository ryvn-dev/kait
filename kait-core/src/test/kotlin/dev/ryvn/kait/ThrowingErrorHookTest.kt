@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.SocketTimeoutException
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** An `onToolError` hook that throws fails the run, and never changes how the call it was told of ended. */
class ThrowingErrorHookTest {
    @Serializable
    private data class Transfer(val amount: Int)

    private val hookFailure = IllegalStateException("the alert channel is down")
    private val arguments = buildJsonObject { put("amount", 100) }
    private val store = InMemoryExecutionStore()

    /** The two ways a write ends unknown while its run goes on: a failure that leaves it open, and a cancellation of its own. */
    private val losses = mapOf("lost answer" to SocketTimeoutException("Read timed out"), "cancelled" to CancellationException("the client gave up"))

    private fun agent(failure: Throwable, saved: ExecutionStore? = null, hook: Throwable = hookFailure) = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall("transfer", arguments), FakeStep.reply("done"))
        maxRetries = 0
        executionStore = saved
        onToolError = { _, _ -> throw hook }
        tools {
            writeTool<Transfer>(
                "transfer", "Transfers money.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "transfer-1" },
            ) { _, _, _ -> throw failure }
        }
    }

    private fun assertUnknown(name: String, thrown: Throwable?) {
        assertIs<UnknownToolOutcomeException>(thrown, "$name: $thrown")
        assertEquals("transfer-1", thrown.intentId, name)
        assertSame(hookFailure, thrown.suppressed.single(), name)
    }

    @Test
    fun `a hook that throws over an unknown write leaves it unknown to the caller and in the events`() = runBlocking {
        for ((name, loss) in losses) {
            val events = mutableListOf<AgentEvent>()
            assertUnknown(name, runCatching { agent(loss).stream("Pay").collect { events += it } }.exceptionOrNull())
            assertEquals(ToolCallOutcome.Unknown, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome, name)
            assertUnknown(name, runCatching { agent(loss).invoke("Pay") }.exceptionOrNull())
        }
    }

    @Test
    fun `a turn whose hook throws over an unknown write records it unknown and stays open`() = runBlocking {
        for ((name, loss) in losses) {
            val store = InMemoryExecutionStore()
            assertUnknown(name, runCatching { agent(loss, store).start("Pay", name, owner = null) }.exceptionOrNull())
            assertEquals(StepKey("tool-call:0:0", 0), store.loadRun(name)!!.outcomeUnknown.single().step, name)
            val record = store.runRecord(name)
            val ends = record["events"]!!.jsonArray.mapNotNull { (it.jsonObject["outcome"] as? JsonPrimitive)?.contentOrNull }
            assertTrue("Unknown" in ends && "Failed" !in ends, "$name: $record")
        }
    }

    @Test
    fun `a durable step whose block catches what the hook left of an unknown write stays started`() = runBlocking {
        for ((name, loss) in losses) {
            val paying = agent(loss)
            val thrown = runCatching {
                paying.runScope(store, name) {
                    durableStep<String>("pay", 1, boundTo = "order-7") { runCatching { paying.invoke("Pay").text }.getOrDefault("skipped") }
                }
            }.exceptionOrNull()
            assertIs<UnknownToolOutcomeException>(thrown, "$name: $thrown")
            assertEquals(StepKey("pay", 1), store.loadRun(name)!!.outcomeUnknown.single().step, name)
        }
    }

    @Test
    fun `a hook that throws over a write that did nothing gives its own failure and the write stays failed`() = runBlocking {
        val refused = ToolException("transfer", "The account is closed.")
        for (hook in listOf(hookFailure, UnknownToolOutcomeException("alert", "alert-1"), CancellationException("the alert timed out"))) {
            val events = mutableListOf<AgentEvent>()
            runCatching { agent(refused, hook = hook).stream("Pay").collect { events += it } }.exceptionOrNull()
                .let { thrown -> if (hook !is CancellationException) assertEquals("$hook", "$thrown") }
            assertEquals(ToolCallOutcome.Failed, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome, "$hook")
        }
    }
}
