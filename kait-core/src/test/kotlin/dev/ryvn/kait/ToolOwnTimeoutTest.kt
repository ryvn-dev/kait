@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ToolAttemptClock
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class OwnLimitInput(val item: String)

/** A tool's own `timeout` replaces the agent's `toolCallTimeout` for that tool, attempt by attempt, with the same outcomes. */
class ToolOwnTimeoutTest {
    private fun calling(name: String) =
        FakeModel.ofSteps(FakeStep.toolCall(name, buildJsonObject { put("item", "a") }), FakeStep.reply("done"))

    private suspend fun <T> TestScope.onTestClock(block: suspend () -> T): T =
        withContext(ToolAttemptClock(testScheduler.timeSource)) { block() }

    private suspend fun TestScope.read(
        own: Duration?,
        agentWide: Duration?,
        takes: Duration,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        attempts: MutableList<Int> = mutableListOf(),
    ): Message.ToolOutput {
        val agent = createAgent {
            model = calling("lookup")
            toolCallTimeout = agentWide
            tools {
                readTool<OwnLimitInput>("lookup", "Lookup", retry = retry, timeout = own) { _ ->
                    attempts += attempts.size + 1
                    delay(takes)
                    "found"
                }
            }
        }
        return onTestClock { agent.invoke("go") }.messages.filterIsInstance<Message.ToolOutput>().single()
    }

    @Test
    fun `the tool's own timeout wins over toolCallTimeout whether longer or shorter, and needs none`() = runTest {
        assertEquals("found", read(own = 100.milliseconds, agentWide = 20.milliseconds, takes = 50.milliseconds).text)

        val shorter = read(own = 20.milliseconds, agentWide = 100.milliseconds, takes = 50.milliseconds)
        assertTrue(shorter.isError && "KAIT-E113" in shorter.text && "20ms" in shorter.text, shorter.text)

        val alone = read(own = 20.milliseconds, agentWide = null, takes = 50.milliseconds)
        assertTrue(alone.isError && "KAIT-E113" in alone.text, alone.text)

        val fallback = read(own = null, agentWide = 20.milliseconds, takes = 50.milliseconds)
        assertTrue(fallback.isError && "KAIT-E113" in fallback.text, fallback.text)
    }

    @Test
    fun `each attempt of a read gets the tool's own timeout anew`() = runTest {
        val attempts = mutableListOf<Int>()
        val output = read(
            own = 20.milliseconds, agentWide = null, takes = 50.milliseconds,
            retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds), attempts = attempts,
        )
        assertEquals(listOf(1, 2, 3), attempts)
        assertTrue("KAIT-E113" in output.text, output.text)
    }

    private fun payer(retry: ToolRetryPolicy, keys: MutableList<String>) = createAgent<Unit> {
        model = calling("pay")
        toolCallTimeout = 10.seconds
        throwOnToolError = true
        tools {
            writeTool<OwnLimitInput>(
                "pay", "Pay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.item}" },
                retry = retry, timeout = 20.milliseconds,
            ) { _, _, key ->
                keys += key
                if (keys.size == 1) delay(1.seconds)
                "paid"
            }
        }
    }

    @Test
    fun `a write past its own timeout without Transient runs once and ends unknown, naming that timeout`() = runTest {
        val keys = mutableListOf<String>()
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            onTestClock { payer(ToolRetryPolicy.Never, keys).invoke("go", context = Unit) }
        }
        assertEquals(1, keys.size)
        assertEquals("KAIT-E123", unknown.code)
        assertEquals(20.milliseconds, assertIs<ToolTimeoutException>(unknown.cause).timeout)
        assertTrue("the tool's timeout" in unknown.message.orEmpty(), unknown.message)
        assertTrue("toolCallTimeout" !in unknown.message.orEmpty(), unknown.message)
    }

    @Test
    fun `a write past its own timeout under Transient repeats with the same key`() = runTest {
        val keys = mutableListOf<String>()
        val retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 10.milliseconds)
        val result = onTestClock { payer(retry, keys).invoke("go", context = Unit) }
        assertEquals("done", result.text)
        assertEquals(listOf("pay:a", "pay:a"), keys)
    }

    @Test
    fun `the manifest names a tool's own timeout and leaves the field out for a tool without one`() {
        val tools = createAgent {
            model = calling("fast")
            tools {
                readTool<OwnLimitInput>("fast", "Fast", timeout = 1500.milliseconds) { input -> input.item }
                readTool<OwnLimitInput>("plain", "Plain") { input -> input.item }
            }
        }.manifest()["tools"]!!.jsonArray.map { it.jsonObject }.associateBy { it["name"]!!.jsonPrimitive.content }
        assertEquals("1.5", tools.getValue("fast")["timeoutSeconds"]!!.jsonPrimitive.content)
        assertTrue("timeoutSeconds" !in tools.getValue("plain"))
    }
}
