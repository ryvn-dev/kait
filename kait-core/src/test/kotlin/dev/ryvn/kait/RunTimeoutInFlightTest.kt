@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class SlowLookup(val city: String)

/** What the run timeout (KAIT-E103) says was still running when it fired. */
class RunTimeoutInFlightTest {
    private val lookup = FakeStep.toolCall("find_hotel", buildJsonObject { put("city", "city-canary") })

    private val hanging = FakeModel { awaitCancellation() }

    private fun agent(
        model: ChatModel,
        toolCallTimeout: Duration? = null,
        wait: suspend () -> Unit = { awaitCancellation() },
    ): SimpleAgent = createAgent {
        this.model = model
        maxRetries = 0
        timeout = 5.seconds
        this.toolCallTimeout = toolCallTimeout
        tools {
            readTool<SlowLookup>("find_hotel", "Finds a hotel.") { _ ->
                wait()
                "found"
            }
        }
    }

    private fun assertNamesModelCall(timeout: KaitTimeoutException) {
        assertEquals(5.seconds, timeout.timeout)
        assertFalse(timeout.perModelCall)
        assertTrue("a model call was still running" in timeout.message!!, timeout.message)
        assertTrue("modelCallTimeout" in timeout.message!!, timeout.message)
        assertFalse("canary" in timeout.message!!, timeout.message)
    }

    private fun assertNamesTool(timeout: KaitTimeoutException) {
        assertEquals(5.seconds, timeout.timeout)
        assertTrue("tool 'find_hotel' was still running" in timeout.message!!, timeout.message)
        assertTrue("toolCallTimeout" in timeout.message!!, timeout.message)
        assertFalse("canary" in timeout.message!!, timeout.message)
    }

    @Test
    fun `a run timeout during a model call names it and modelCallTimeout`() = runTest {
        assertNamesModelCall(assertFailsWith { agent(hanging).invoke("prompt-canary") })
        assertNamesModelCall(assertFailsWith { agent(hanging).stream("prompt-canary").collect() })
    }

    @Test
    fun `a run timeout during a tool names the tool and toolCallTimeout`() = runTest {
        assertNamesTool(assertFailsWith { agent(FakeModel.ofSteps(lookup)).invoke("prompt-canary") })
    }

    @Test
    fun `a run scope's timeout names the port call that was running`() = runTest {
        assertNamesModelCall(
            assertFailsWith {
                agent(hanging).runScope { model.complete(ModelPortRequest(listOf(Message.User("prompt-canary")))) }
            },
        )
        val call = ToolCall("c1", "find_hotel", buildJsonObject { put("city", "city-canary") })
        assertNamesTool(assertFailsWith { agent(FakeModel.scripted("unused")).runScope { tools.call(call, 0, 0) } })
        val stored = InMemoryExecutionStore()
        assertNamesTool(assertFailsWith { agent(FakeModel.scripted("unused")).runScope(stored, "slow") { tools.call(call, 0, 0) } })
    }

    @Test
    fun `a run timeout while nothing of the agent runs says only the run timeout`() = runTest {
        val timeout = assertFailsWith<KaitTimeoutException> {
            agent(FakeModel.scripted("fast")).runScope {
                model.complete(ModelPortRequest(listOf(Message.User("prompt-canary"))))
                awaitCancellation()
            }
        }
        assertFalse("still running" in timeout.message!!, timeout.message)
        assertTrue("Raise timeout in createAgent" in timeout.message!!, timeout.message)
        val oneCall = KaitTimeoutException(1.seconds, perModelCall = true)
        assertSame(oneCall, oneCall.withStillRunning("tool 'find_hotel' was still running"))
    }

    @Test
    fun `calls that ended before the timeout are not named, and of two running the first is`() = runTest {
        val slowSecond = agent(FakeModel.ofSteps(lookup, FakeStep.reply("done")), wait = { delay(1.seconds) })
        assertEquals("done", slowSecond.invoke("prompt-canary").text)

        val both = assertFailsWith<KaitTimeoutException> {
            agent(hanging).runScope {
                val call = ToolCall("c1", "find_hotel", buildJsonObject { put("city", "city-canary") })
                coroutineScope {
                    launch { tools.call(call, 0, 0) }
                    launch { delay(1.seconds); model.complete(ModelPortRequest(listOf(Message.User("prompt-canary")))) }
                }
            }
        }
        assertNamesTool(both)
    }

    @Test
    fun `the afterAgent hooks of a timed-out run see the same message`() = runTest {
        var seen: Throwable? = null
        val agent = createAgent<Unit> {
            model = hanging
            maxRetries = 0
            timeout = 5.seconds
            middleware {
                afterAgent { state, end, _ ->
                    seen = (end as RunEnd.Failed).error
                    state
                }
            }
        }
        val thrown = assertFailsWith<KaitTimeoutException> { agent.invoke("prompt-canary", Unit) }
        assertNamesModelCall(thrown)
        assertEquals(thrown.message, seen!!.message)
    }
}
