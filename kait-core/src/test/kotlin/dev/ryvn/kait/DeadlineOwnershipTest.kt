@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class OwnershipProbe(val note: String = "")

class DeadlineOwnershipTest {

    private class Ends : AgentMiddleware<Unit> {
        val ends = CopyOnWriteArrayList<RunEnd>()

        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState {
            ends += end
            return state
        }
    }

    /** [failure] is no cancellation, since nobody cancelled the run, and its cause is the time limit that ended it. */
    private fun assertOwnTimeout(failure: Throwable?) {
        assertIs<IllegalStateException>(failure)
        assertFalse(failure is CancellationException, "$failure")
        assertIs<TimeoutCancellationException>(failure.cause)
    }

    private fun RunEnd.isRunTimeout(): Boolean = this is RunEnd.Failed && error is KaitTimeoutException

    @Test
    fun `withDeadline reports its own expiry as the deadline timeout`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }

        val failure = agent.runScope {
            runCatching { withDeadline(50.milliseconds) { delay(1.seconds) } }.exceptionOrNull()
        }

        val timeout = assertIs<KaitTimeoutException>(failure)
        assertEquals(50.milliseconds, timeout.timeout)
        assertEquals(
            "KAIT-E103: withDeadline timed out after 50ms. Its block had not ended. Raise the timeout passed to withDeadline, or shorten the block.",
            timeout.message,
        )
    }

    @Test
    fun `an inner withDeadline that expires first reports its own timeout through the outer one`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }

        val failure = agent.runScope {
            runCatching {
                withDeadline(30.seconds) { withDeadline(5.milliseconds) { delay(1.seconds) } }
            }.exceptionOrNull()
        }

        assertEquals(5.milliseconds, assertIs<KaitTimeoutException>(failure).timeout)
    }

    @Test
    fun `an outer withDeadline that expires first reports its own timeout, not the inner one`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }

        val failure = agent.runScope {
            runCatching {
                withDeadline(50.milliseconds) { withDeadline(30.seconds) { delay(1.seconds) } }
            }.exceptionOrNull()
        }

        assertEquals(50.milliseconds, assertIs<KaitTimeoutException>(failure).timeout)
    }

    @Test
    fun `a withTimeout in a run scope with a timeout fails the scope and is not its deadline`() = runTest {
        val ends = Ends()
        val agent = createAgent {
            model = FakeModel.scripted("x")
            timeout = 30.seconds
            middleware { use(ends) }
        }

        val failure = runCatching {
            agent.runScope { withTimeout(5.milliseconds) { delay(1.seconds) } }
        }.exceptionOrNull()

        assertOwnTimeout(failure)
        assertEquals(failure, assertIs<RunEnd.Failed>(ends.ends.single()).error)
    }

    @Test
    fun `a withTimeout in a hook during a run with a timeout fails the run and is not the run timeout`() = runTest {
        val ends = Ends()
        val agent = createAgent {
            model = FakeModel.scripted("x")
            timeout = 30.seconds
            maxRetries = 0
            middleware {
                beforeModel { state -> withTimeout(5.milliseconds) { delay(1.seconds) }; state }
                use(ends)
            }
        }

        val failure = runCatching { agent.invoke("hi") }.exceptionOrNull()

        assertOwnTimeout(failure)
        assertEquals(failure, assertIs<RunEnd.Failed>(ends.ends.single()).error)
    }

    @Test
    fun `a caller timeout around invoke is not reported to afterAgent as the run timeout`() = runTest {
        val ends = Ends()
        val agent = createAgent {
            model = FakeModel { delay(1.seconds); ModelResponse(Message.Assistant("late"), Usage(1, 1), FinishReason.Stop) }
            timeout = 30.seconds
            maxRetries = 0
            middleware { use(ends) }
        }

        val failure = runCatching { withTimeout(50.milliseconds) { agent.invoke("hi") } }.exceptionOrNull()

        assertIs<TimeoutCancellationException>(failure)
        assertFalse(failure is KaitTimeoutException)
        assertFalse(ends.ends.single().isRunTimeout(), "${ends.ends}")
    }

    @Test
    fun `a caller timeout around a stream is not reported to afterAgent as the run timeout`() = runTest {
        val ends = Ends()
        val agent = createAgent {
            model = FakeModel { delay(1.seconds); ModelResponse(Message.Assistant("late"), Usage(1, 1), FinishReason.Stop) }
            timeout = 30.seconds
            maxRetries = 0
            middleware { use(ends) }
        }

        val failure = runCatching { withTimeout(50.milliseconds) { agent.stream("hi").toList() } }.exceptionOrNull()

        assertIs<TimeoutCancellationException>(failure)
        assertFalse(ends.ends.single().isRunTimeout(), "${ends.ends}")
    }

    @Test
    fun `the run's own timeout still ends Failed with KAIT-E103 for that timeout`() = runTest {
        val ends = Ends()
        val agent = createAgent {
            model = FakeModel { delay(1.seconds); ModelResponse(Message.Assistant("late"), Usage(1, 1), FinishReason.Stop) }
            timeout = 50.milliseconds
            maxRetries = 0
            middleware { use(ends) }
        }

        val failure = assertFailsWith<KaitTimeoutException> { agent.invoke("hi") }

        assertEquals(50.milliseconds, failure.timeout)
        val end = assertIs<RunEnd.Failed>(ends.ends.single())
        assertEquals(50.milliseconds, assertIs<KaitTimeoutException>(end.error).timeout)
    }

    @Test
    fun `a withTimeout in a run nested in a run scope is not reported as the scope deadline`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            timeout = 30.seconds
            maxRetries = 0
            middleware { beforeModel { state -> withTimeout(5.milliseconds) { delay(1.seconds) }; state } }
        }

        val failure = agent.runScope { runCatching { agent.invoke("hi") }.exceptionOrNull() }

        assertOwnTimeout(failure)
    }

    @Test
    fun `a withTimeout inside a read tool is a tool error that names neither the run nor the tool timeout`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("probe"), FakeStep.reply("done"))
            timeout = 30.seconds
            maxRetries = 0
            tools {
                readTool<OwnershipProbe>("probe", "Times out inside") {
                    withTimeout(5.milliseconds) { delay(1.seconds) }
                    "never"
                }
            }
        }

        val result = agent.invoke("hi")

        assertEquals("done", result.text)
        val output = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError, output.text)
        assertFalse("tool timeout" in output.text || "KAIT-E103" in output.text, output.text)
    }
}
