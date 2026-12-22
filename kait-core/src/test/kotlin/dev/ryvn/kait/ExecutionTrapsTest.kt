@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.LoopRun
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class ExecutionTrapsTest {

    @Test
    fun unknownKeysAreRejectedLikeTheSchemaSays() = runTest {
        val model = FakeModel.scripted(
            """{"label":"positive","score":0.9,"confidence":"high"}""",
            """{"label":"positive","score":0.9}""",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        agent.invoke<DecodedSentiment>("Classify")
        assertTrue(
            "\"additionalProperties\":false" in model.requests.first().responseSchema.toString(),
            model.requests.first().responseSchema.toString(),
        )
        assertEquals(2, model.requests.size, "extra key was accepted silently")
    }

    @Test
    fun aHandlerKeptPastTheRunCannotExecuteTheTool() = runTest {
        val runs = AtomicInteger(0)
        var kept: (suspend (ToolCallRequest) -> ToolResult)? = null
        var keptRequest: ToolCallRequest? = null
        val agent = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("ping"), FakeStep.reply("done")))
            maxRetries = 0
            tools { readTool<PingInput>("ping", "Ping") { _, _ -> runs.incrementAndGet(); "pong" } }
            middleware {
                wrapToolCall { request, handler ->
                    kept = handler
                    keptRequest = request
                    ToolResult(request.call.id, "pending")
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        val late = runCatching { kept!!(keptRequest!!) }
        assertEquals(0, runs.get(), "tool ran after the run ended: $late")
        assertTrue(late.exceptionOrNull() is KaitConfigurationException, "$late")
    }

    @Test
    fun transientRetryDoesNotRetryDenialsOrConfigurationErrors() = runTest {
        val deniedRuns = AtomicInteger(0)
        val configRuns = AtomicInteger(0)
        val agent = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.toolCall("denied"),
                    FakeStep.reply("done"),
                ),
            )
            maxRetries = 0
            tools {
                readTool<PingInput>(
                    "denied", "Denied",
                    retry = ToolRetryPolicy.Transient(3, 1.milliseconds),
                ) { _, _ ->
                    deniedRuns.incrementAndGet()
                    throw ToolDeniedException("denied", "no")
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(1, deniedRuns.get())
        val misconfigured = createAgent {
            model = FakeModel(listOf(FakeStep.toolCall("misconfigured"), FakeStep.reply("done")))
            maxRetries = 0
            tools {
                readTool<PingInput>(
                    "misconfigured", "Misconfigured",
                    retry = ToolRetryPolicy.Transient(3, 1.milliseconds),
                ) { _, _ ->
                    configRuns.incrementAndGet()
                    throw KaitConfigurationException("KAIT-E999", "bad setup")
                }
            }
        }
        assertFailsWith<KaitConfigurationException> { misconfigured.invoke("go") }
        assertEquals(1, configRuns.get())
    }

    @Test
    fun afterAgentOwnTimeoutFailsTheRunWithoutSkippingRemainingHooks() = runTest {
        var remainingHookRan = false
        val agent = createAgent {
            model = FakeModel.scripted("answer")
            maxRetries = 0
            middleware {
                afterAgent { state ->
                    remainingHookRan = true
                    state
                }
                afterAgent { state ->
                    withTimeout(1.milliseconds) { delay(100.milliseconds) }
                    state
                }
            }
        }
        val failure = runCatching { agent.invoke("go") }.exceptionOrNull()
        assertTrue(remainingHookRan, "remaining afterAgent hooks were skipped")
        assertTrue(failure is IllegalStateException, "unexpected failure: $failure")
        assertTrue(
            "cleanupTimeout" in failure.message!!,
            "failure does not name the fix: ${failure.message}",
        )
    }

    @Test
    fun simpleAgentValidatesMaxReasksLikeTypedAgent() {
        assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                maxReasks = -1
            }
        }
    }

    @Test
    fun manifestLimitsIncludeRetriesAndModelCallTimeout() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            maxRetries = 5
            modelCallTimeout = 7.seconds
        }
        val limits = agent.manifest()["limits"]!!.jsonObject
        assertEquals("5", limits["retries"]!!.jsonPrimitive.content)
        assertEquals("7", limits["modelCallTimeoutSeconds"]!!.jsonPrimitive.content)
    }

    @Test
    fun `the manifest names toolCallTimeout, and a limit under a second is not 0`() {
        val limits = createAgent {
            model = FakeModel.scripted("x")
            modelCallTimeout = 1500.milliseconds
            toolCallTimeout = 500.milliseconds
        }.manifest()["limits"]!!.jsonObject
        assertEquals("1.5", limits["modelCallTimeoutSeconds"]!!.jsonPrimitive.content)
        assertEquals("0.5", limits["toolCallTimeoutSeconds"]!!.jsonPrimitive.content)
        assertEquals("120", limits["timeoutSeconds"]!!.jsonPrimitive.content)
    }

    @Test
    fun perCallTimeoutMessageNamesBothBounds() {
        val message = KaitTimeoutException(1.seconds, perModelCall = true).message!!
        assertTrue("each provider request" in message, message)
        assertTrue("wait for each stream chunk" in message, message)
        assertTrue("KaitRun.callModel" in message, message)
    }

    @Test
    fun limitCountersAreNotStoredInPublicAttributes() {
        val run = LoopRun("run-1")
        run.attributes["modelCalls:1"] = "junk"
        assertEquals(1, run.counter("modelCalls:1").incrementAndGet())
        assertEquals(2, run.counter("modelCalls:1").incrementAndGet())
        assertEquals(mapOf("modelCalls:1" to "junk"), run.attributes.toMap())
    }
}
