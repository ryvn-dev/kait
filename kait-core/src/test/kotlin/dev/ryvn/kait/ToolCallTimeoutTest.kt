@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.ToolAttemptClock
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

@Serializable
private data class TimedLookup(val item: String)

/**
 * toolCallTimeout bounds each run of a tool's handler: a read that runs over fails that attempt with KAIT-E113 and
 * retries under Transient, a write retries with the same key only under Transient and is otherwise unknown
 * (KAIT-E123), a late answer is dropped, and the run's own end always wins.
 */
class ToolCallTimeoutTest {
    private fun calling(name: String) =
        FakeModel.ofSteps(FakeStep.toolCall(name, buildJsonObject { put("item", "a") }), FakeStep.reply("done"))

    private suspend fun <T> TestScope.onTestClock(block: suspend () -> T): T =
        withContext(ToolAttemptClock(testScheduler.timeSource)) { block() }

    private fun AgentResult.toolOutput(): Message.ToolOutput = messages.filterIsInstance<Message.ToolOutput>().single()

    /** What this model read of its call in the turn [open] left open for the started step. */
    private fun FakeModel.toolOutput(open: ExecutionConflictException): Message.ToolOutput {
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
        return requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
    }

    private fun reads(
        limit: Duration? = 20.milliseconds,
        retry: ToolRetryPolicy = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds),
        throwErrors: Boolean = false,
        runTimeout: Duration? = 120.seconds,
        handler: suspend (Int) -> String,
    ): SimpleAgent {
        var attempts = 0
        return createAgent {
            model = calling("lookup")
            toolCallTimeout = limit
            timeout = runTimeout
            throwOnToolError = throwErrors
            tools {
                readTool<TimedLookup>("lookup", "Lookup", retry = retry) { handler(++attempts) }
            }
        }
    }

    @Test
    fun `readTimeout - a read past the limit fails that attempt and the next attempt answers inside one call`() = runTest {
        val agent = reads { attempt ->
            delay(if (attempt == 1) 21.milliseconds else 19.milliseconds)
            "found on attempt $attempt"
        }
        val started = testScheduler.currentTime
        val events = onTestClock { agent.stream("go").toList() }
        val waited = testScheduler.currentTime - started

        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(1, events.count { it is AgentEvent.ToolStarted })
        assertEquals("found on attempt 2", finished.result)
        assertFalse(finished.isError)
        assertTrue(waited in 44L..49L, "20 ms limit, a 5 to 10 ms wait and 19 ms: $waited")
    }

    @Test
    fun `readTimeout - a read that runs over on every attempt fails with KAIT-E113 for the model or the caller`() = runTest {
        var attempts = 0
        val output = onTestClock {
            reads { attempts = it; delay(1.seconds); "never" }.invoke("go").toolOutput()
        }
        assertEquals(3, attempts)
        assertTrue(output.isError)
        assertTrue("KAIT-E113" in output.text && "20ms" in output.text, output.text)

        val thrown = assertFailsWith<ToolTimeoutException> {
            onTestClock { reads(throwErrors = true) { delay(1.seconds); "never" }.invoke("go") }
        }
        assertEquals("KAIT-E113", thrown.code)
        assertEquals(20.milliseconds, thrown.timeout)
        assertTrue("toolCallTimeout" in thrown.message.orEmpty(), thrown.message)
    }

    @Test
    fun `readTimeout - a read with no retry policy makes one attempt and fails with KAIT-E113`() = runTest {
        var attempts = 0
        val output = onTestClock {
            reads(retry = ToolRetryPolicy.Never) { attempts = it; delay(1.seconds); "never" }.invoke("go").toolOutput()
        }
        assertEquals(1, attempts)
        assertTrue("KAIT-E113" in output.text, output.text)
    }

    @Test
    fun `the limit does not count the wait between attempts`() = runTest {
        val agent = reads(retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.seconds)) { attempt ->
            if (attempt == 1) throw IOException("reset")
            delay(19.milliseconds)
            "found"
        }
        val output = onTestClock { agent.invoke("go") }.toolOutput()
        assertEquals("found", output.text)
    }

    @Test
    fun `late - what a read returns or throws after its limit, swallowing the cancellation, is dropped`() = runTest {
        val lateReturn = onTestClock {
            reads(retry = ToolRetryPolicy.Never) {
                try {
                    delay(1.seconds)
                    "on time"
                } catch (_: CancellationException) {
                    "late answer"
                }
            }.invoke("go").toolOutput()
        }
        assertTrue("KAIT-E113" in lateReturn.text && "late answer" !in lateReturn.text, lateReturn.text)

        val lateThrow = assertFailsWith<ToolTimeoutException> {
            onTestClock {
                reads(retry = ToolRetryPolicy.Never, throwErrors = true) {
                    try {
                        delay(1.seconds)
                    } catch (_: CancellationException) {
                        throw IllegalStateException("late failure")
                    }
                    "on time"
                }.invoke("go")
            }
        }
        assertEquals("late failure", lateThrow.suppressed.single().message)
    }

    @Test
    fun `late - a handler that blocks past its limit without suspending has its answer dropped`() = runTest {
        val clock = TestTimeSource()
        fun blocking(takes: Duration) = createAgent {
            model = calling("lookup")
            toolCallTimeout = 20.milliseconds
            tools {
                readTool<TimedLookup>("lookup", "Lookup") { _ ->
                    clock += takes
                    "answered after $takes"
                }
            }
        }
        val over = withContext(ToolAttemptClock(clock)) { blocking(21.milliseconds).invoke("go") }.toolOutput()
        assertTrue("KAIT-E113" in over.text, over.text)
        val inside = withContext(ToolAttemptClock(clock)) { blocking(19.milliseconds).invoke("go") }.toolOutput()
        assertEquals("answered after 19ms", inside.text)
    }

    @Test
    fun `timerRace - an answer at the very end of the limit is over it, ends the call once and leads to one next attempt at most`() = runTest {
        for (blocks in listOf(true, false)) for (retries in listOf(false, true)) {
            val name = "blocks: $blocks, retries: $retries"
            val clock = TestTimeSource()
            var attempts = 0
            val policy = if (retries) ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds) else ToolRetryPolicy.Never
            val agent = reads(retry = policy) { attempt ->
                attempts = attempt
                val takes = if (attempt == 1) 20.milliseconds else 19.milliseconds
                if (blocks) clock += takes else delay(takes)
                "answer $attempt"
            }

            val events = withContext(ToolAttemptClock(if (blocks) clock else testScheduler.timeSource)) { agent.stream("go").toList() }

            val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
            assertEquals(1, events.count { it is AgentEvent.Completed }, name)
            assertEquals(if (retries) 2 else 1, attempts, name)
            if (retries) assertEquals("answer 2", finished.result, name) else assertTrue("KAIT-E113" in finished.result, "$name: ${finished.result}")
            assertEquals(if (retries) ToolCallOutcome.Completed else ToolCallOutcome.Failed, finished.outcome, name)
        }
    }

    private class Payments {
        val keys = mutableListOf<String>()
    }

    private fun payer(
        payments: Payments,
        retry: ToolRetryPolicy,
        store: ExecutionStore? = null,
        throwErrors: Boolean = false,
        asked: FakeModel = calling("pay"),
        takes: (Int) -> Duration,
    ): SimpleAgent = createAgent {
        model = asked
        toolCallTimeout = 20.milliseconds
        throwOnToolError = throwErrors
        executionStore = store
        tools {
            writeTool<TimedLookup>(
                "pay", "Pay",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "pay:${input.item}" },
                retry = retry,
            ) { _, _, key ->
                payments.keys += key
                try {
                    delay(takes(payments.keys.size))
                } catch (_: CancellationException) {
                    return@writeTool "paid late"
                }
                "paid"
            }
        }
    }

    @Test
    fun `writeTimeout - a write without Transient that runs over is not retried and its outcome is unknown`() = runTest {
        val payments = Payments()
        val output = onTestClock { payer(payments, ToolRetryPolicy.Never) { 1.seconds }.invoke("go") }.toolOutput()
        assertEquals(1, payments.keys.size)
        assertTrue(output.isError)
        assertEquals(TOLD_UNKNOWN, output.text)

        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            onTestClock { payer(Payments(), ToolRetryPolicy.Never, throwErrors = true) { 1.seconds }.invoke("go") }
        }
        assertTrue("toolCallTimeout" in thrown.message!!, thrown.message)
        assertEquals("pay:a", thrown.intentId)
        assertEquals("KAIT-E113", assertIs<ToolTimeoutException>(thrown.cause).code)
    }

    @Test
    fun `writeTimeout - a write with Transient runs again with the same key after a timed-out attempt`() = runTest {
        val payments = Payments()
        val output = onTestClock {
            payer(payments, ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds)) { attempt ->
                if (attempt == 1) 1.seconds else 5.milliseconds
            }.invoke("go")
        }.toolOutput()
        assertEquals("paid", output.text)
        assertEquals(listOf("pay:a", "pay:a"), payments.keys)
    }

    @Test
    fun `writeTimeout - a write with Transient that runs over every time ends unknown with the timeout as cause`() = runTest {
        val payments = Payments()
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            onTestClock {
                payer(payments, ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 10.milliseconds), throwErrors = true) {
                    1.seconds
                }.invoke("go")
            }
        }
        assertEquals(listOf("pay:a", "pay:a"), payments.keys)
        assertIs<ToolTimeoutException>(thrown.cause)
    }

    @Test
    fun `writeTimeout - a durable turn's timed-out write leaves its step started and records the attempt as KAIT-E113`() = runTest {
        val store = InMemoryExecutionStore()
        val payments = Payments()
        val asked = calling("pay")
        val open = assertFailsWith<ExecutionConflictException> {
            onTestClock { payer(payments, ToolRetryPolicy.Never, store, asked = asked) { 1.seconds }.start("go", "timed-write", owner = null) }
        }
        val output = asked.toolOutput(open)
        assertEquals(TOLD_UNKNOWN, output.text)
        assertIs<StepRecord.Started>(store.loadRun("timed-write")!!.stepRecord(StepKey("tool-call:0:0", 0)))
        val events = store.runRecord("timed-write")["events"]!!.jsonArray.map { it.jsonObject }
        val failed = events.single { it["kind"]!!.jsonPrimitive.content == "attempt.failed" }
        assertEquals("KAIT-E113", failed["code"]!!.jsonPrimitive.content)
        assertNull(events.firstOrNull { it["kind"]!!.jsonPrimitive.content == "retry.scheduled" })
    }

    @Test
    fun `cancelMatrix - a run timeout at the same instant as the limit ends the run, not the attempt`() = runTest {
        var attempts = 0
        val error = assertFailsWith<KaitTimeoutException> {
            onTestClock { reads(runTimeout = 20.milliseconds) { attempts = it; delay(1.seconds); "never" }.invoke("go") }
        }
        assertFalse(error.perModelCall)
        assertEquals(1, attempts)
    }

    @Test
    fun `cancelMatrix - a wait the run timeout would cut after a timed-out attempt is not started`() = runTest {
        var attempts = 0
        val agent = reads(
            retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds),
            runTimeout = 500.milliseconds,
        ) { attempts = it; delay(1.seconds); "never" }
        val result = onTestClock { agent.invoke("go") }
        assertEquals(1, attempts)
        assertTrue("KAIT-E113" in result.toolOutput().text, result.toolOutput().text)
        assertTrue(testScheduler.currentTime < 500, "${testScheduler.currentTime}")
    }

    @Test
    fun `cancelMatrix - cancelling the caller during an attempt or during the wait cancels the run and retries nothing`() = runTest {
        for (during in listOf("attempt", "wait")) {
            var attempts = 0
            val entered = CompletableDeferred<Unit>()
            val agent = reads { attempt ->
                attempts = attempt
                entered.complete(Unit)
                delay(1.seconds)
                "never"
            }
            val run = async { onTestClock { agent.invoke("go") } }
            entered.await()
            if (during == "wait") testScheduler.advanceTimeBy(25)
            run.cancel()
            advanceUntilIdle()
            assertTrue(run.isCancelled, during)
            assertEquals(1, attempts, during)
        }
    }

    @Test
    fun `cancelMatrix - a write that returned as its caller left is completed within its limit and unknown past it`() = runTest {
        suspend fun stepAfter(takes: Duration): StepRecord? {
            val clock = TestTimeSource()
            val store = InMemoryExecutionStore()
            lateinit var run: Job
            val agent = createAgent {
                model = calling("pay")
                toolCallTimeout = 20.milliseconds
                executionStore = store
                tools {
                    writeTool<TimedLookup>(
                        "pay", "Pay", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.item}" },
                    ) { _, _, _ ->
                        clock += takes
                        run.cancel()
                        "paid"
                    }
                }
            }
            run = launch(ToolAttemptClock(clock), start = CoroutineStart.LAZY) { agent.start("go", "left", owner = null) }
            run.join()
            return store.loadRun("left")!!.stepRecord(StepKey("tool-call:0:0", 0))
        }
        assertIs<StepRecord.Completed>(stepAfter(19.milliseconds))
        assertIs<StepRecord.Started>(stepAfter(21.milliseconds))
    }

    @Test
    fun `cancelMatrix - a timeout the handler runs into itself is not KAIT-E113 and is not retried`() = runTest {
        var attempts = 0
        val output = onTestClock {
            reads { attempts = it; withTimeout(5.milliseconds) { delay(1.seconds) }; "never" }.invoke("go")
        }.toolOutput()
        assertEquals(1, attempts)
        assertTrue("timed out" in output.text && "KAIT-E113" !in output.text, output.text)
    }

    @Test
    fun `timerRace - a write's lease ending at the same instant as the limit leaves the lease's unknown outcome`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val payments = Payments()
        val asked = calling("pay")
        val reported = mutableListOf<String?>()
        val agent = createAgent {
            model = asked
            executionStore = store
            onToolError = { _, error -> reported += error.message }
            timeout = null
            toolCallTimeout = 10.minutes + 30.seconds
            tools {
                writeTool<TimedLookup>(
                    "pay", "Pay",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.item}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds),
                ) { _, _, key ->
                    payments.keys += key
                    delay(1.hours)
                    "paid"
                }
            }
        }
        val output = asked.toolOutput(assertFailsWith<ExecutionConflictException> { onTestClock { agent.start("go", "raced", owner = null) } })
        assertEquals(1, payments.keys.size)
        assertEquals(TOLD_UNKNOWN, output.text)
        val said = reported.single()!!
        assertTrue("lease" in said && "unknown" in said && "toolCallTimeout" !in said, said)
    }

    /** When each attempt of one read began, and what the model read of it, called by [call]: over the limit, then broken, then answered. */
    private suspend fun TestScope.attemptsOf(retry: ToolRetryPolicy, call: suspend (SimpleAgent) -> AgentResult): Pair<List<Long>, Message.ToolOutput> {
        val began = mutableListOf<Long>()
        val agent = createAgent {
            model = calling("lookup")
            toolCallTimeout = 20.milliseconds
            maxRetries = 5
            executionStore = InMemoryExecutionStore()
            tools {
                readTool<TimedLookup>("lookup", "Lookup", retry = retry) {
                    began += testScheduler.currentTime
                    when (began.size) {
                        1 -> delay(1.seconds)
                        2 -> throw IOException("reset")
                    }
                    "found on attempt ${began.size}"
                }
            }
        }
        val output = onTestClock { call(agent) }.toolOutput()
        return began to output
    }

    @Test
    fun `invoke and a turn retry a tool by the same policy, and neither maxRetries nor the limit retries one without a policy`() = runTest {
        val calls = mapOf<String, suspend (SimpleAgent) -> AgentResult>(
            "invoke" to { agent -> agent.invoke("go") },
            "start" to { agent -> assertIs<Turn.Completed>(agent.start("go", "retried", owner = null)).result },
        )
        for ((name, call) in calls) {
            val (began, output) = attemptsOf(ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 100.milliseconds), call)
            assertEquals(3, began.size, name)
            assertTrue(began[1] - began[0] in 70L..120L, "$name: 20 ms limit and a 50 to 100 ms wait, but $began")
            assertTrue(began[2] - began[1] in 100L..200L, "$name: a 100 to 200 ms wait, but $began")
            assertEquals("found on attempt 3", output.text, name)
            assertFalse(output.isError, name)

            val (single, refused) = attemptsOf(ToolRetryPolicy.Never, call)
            assertEquals(1, single.size, name)
            assertTrue(refused.isError && "KAIT-E113" in refused.text, "$name: ${refused.text}")
        }
    }

    @Test
    fun `settings - toolCallTimeout must be from 1 millisecond to 24 hours`() {
        for (bad in listOf(Duration.ZERO, (-1).seconds, 999.microseconds, 24.hours + 1.milliseconds, Duration.INFINITE)) {
            val refused = assertFailsWith<KaitConfigurationException> {
                createAgent { model = calling("lookup"); toolCallTimeout = bad }
            }
            assertEquals("KAIT-E216", refused.code, bad.toString())
            assertTrue("toolCallTimeout" in refused.message.orEmpty(), refused.message)
        }
        for (good in listOf(null, 1.milliseconds, 24.hours)) createAgent { model = calling("lookup"); toolCallTimeout = good }
    }
}
