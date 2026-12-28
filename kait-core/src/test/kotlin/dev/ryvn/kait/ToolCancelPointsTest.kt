@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class CancelItem(val item: String)

/**
 * A run cut at each place a tool call waits: what the collector saw, how the run failed, and that no handler started
 * after the cut. The expected transcripts were recorded from the runtime before the tool pipeline left the loop.
 */
class ToolCancelPointsTest {
    private val runs = AtomicInteger()
    private val admissions = AtomicInteger()
    private val reached = CompletableDeferred<Unit>()
    private val hold = CompletableDeferred<Unit>()
    private val transcript = CopyOnWriteArrayList<String>()
    private val arguments = buildJsonObject { put("item", "x") }

    private suspend fun barrier() {
        reached.complete(Unit)
        hold.await()
    }

    private fun note(event: AgentEvent) {
        transcript += when (event) {
            is AgentEvent.ToolStarted -> "started ${event.name}"
            is AgentEvent.ToolFinished -> "finished ${event.name} ${event.outcome} error=${event.isError}: ${event.result}"
            is AgentEvent.Completed -> "completed: ${event.text}"
            is AgentEvent.Token -> "token ${event.text}"
            else -> event::class.simpleName ?: "event"
        }
    }

    private fun describe(failure: Throwable?): String = buildString {
        if (failure == null) {
            append("no failure")
            return@buildString
        }
        append("failed ").append(failure::class.simpleName).append(": ").append(failure.message)
        failure.suppressed.forEach { append("\n  suppressed ").append(it::class.simpleName).append(": ").append(it.message) }
    }

    private fun normalized(lines: List<String>): String =
        lines.joinToString("\n")
            .replace(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), "<uuid>")
            .replace(Regex("Timed out after (\\S+) of _virtual_ [^\\n]*"), "Timed out after $1 (virtual time)")

    /** Runs [block] until the barrier is reached, cuts it there, and returns the transcript with the handlers run after the cut. */
    private suspend fun TestScope.cut(point: String, block: suspend () -> Unit): String {
        var failure: Throwable? = null
        val job = launch {
            try {
                block()
            } catch (e: Throwable) {
                failure = e
                throw e
            }
        }
        reached.await()
        val before = runs.get()
        job.cancel(CancellationException("cut at $point"))
        job.join()
        return normalized(transcript + describe(failure) + "handlers after the cut: ${runs.get() - before}")
    }

    private fun steps(tool: String): FakeModel =
        FakeModel.ofSteps(FakeStep.toolCall(tool, buildJsonObject { put("item", "x") }), FakeStep.reply("done"))

    private fun agent(chatModel: ChatModel, configure: AgentBuilder<Unit>.() -> Unit): SimpleAgent = createAgent {
        model = chatModel
        maxRetries = 0
        configure()
    }

    private fun AgentBuilder<Unit>.lookup(
        allow: suspend () -> ToolDecision = { ToolDecision.Allow },
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        handler: suspend () -> String = {
            runs.incrementAndGet()
            "found x"
        },
    ) {
        tools { readTool<CancelItem>("lookup", "Look up an item", allow = { _, _ -> allow() }, retry = retry) { _, _ -> handler() } }
    }

    private fun AgentBuilder<Unit>.refund(handler: suspend () -> String = { runs.incrementAndGet(); "refunded x" }) {
        tools {
            writeTool<CancelItem>(
                "refund", "Refund an item",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "refund:${input.item}" },
            ) { _, _, _ -> handler() }
        }
    }

    @Test
    fun `a cut while the gate's allow check waits runs no handler`() = runTest {
        val agent = agent(steps("lookup")) { lookup(allow = { barrier(); ToolDecision.Allow }) }

        assertEquals(AT_GATE, cut("gate") { agent.stream("go").collect { note(it) } })
        assertEquals(0, runs.get())
    }

    @Test
    fun `a cut while a wrapToolCall middleware waits before its handler runs no handler`() = runTest {
        val agent = agent(steps("lookup")) {
            lookup()
            middleware {
                wrapToolCall { request, handler ->
                    barrier()
                    handler(request)
                }
            }
        }

        assertEquals(IN_MIDDLEWARE, cut("middleware") { agent.stream("go").collect { note(it) } })
        assertEquals(0, runs.get())
    }

    @Test
    fun `a cut while a write waits for the collector to take its start runs no handler`() = runTest {
        val agent = agent(steps("refund")) { refund() }

        val seen = cut("start await") {
            agent.stream("go").collect { event ->
                note(event)
                if (event is AgentEvent.ToolStarted) barrier()
            }
        }

        assertEquals(AT_START_AWAIT, seen)
        assertEquals(0, runs.get())
    }

    @Test
    fun `a cut while a run scope's events callback takes the start runs no handler`() = runTest {
        val agent = agent(FakeModel.scripted("unused")) { lookup() }

        val seen = cut("emit") {
            agent.runScope(Unit, events = { event ->
                note(event)
                if (event is AgentEvent.ToolStarted) barrier()
            }) { tools.call(ToolCall("c1", "lookup", arguments), step = 0, index = 0) }
        }

        assertEquals(AT_EMIT, seen)
        assertEquals(0, runs.get())
    }

    @Test
    fun `a cut while a parallel call waits for a permit never starts it`() = runTest {
        val model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("c1", "lookup", arguments), ToolCall("c2", "lookup", arguments))),
                    finishReason = FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("done"))
            }
        }
        val agent = agent(model) {
            maxParallelTools = 1
            lookup(handler = {
                runs.incrementAndGet()
                barrier()
                "found x"
            })
        }

        assertEquals(AT_SEMAPHORE, cut("semaphore") { agent.stream("go").collect { note(it) } })
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut while a recorded turn write runs under its lease leaves its step started`() = runTest {
        val store = InMemoryExecutionStore()
        val agent = agent(steps("refund")) {
            executionStore = store
            refund {
                runs.incrementAndGet()
                barrier()
                "refunded x"
            }
        }

        val seen = cut("lease") { agent.start("go", runId = "cut-lease", owner = null) }
        val stored = store.loadRun("cut-lease")!!

        assertEquals(AT_LEASE, seen + "\nrun ${stored.run.status}, step ${stored.stepRecord(StepKey("tool-call:0:0", 0))?.let { it::class.simpleName }}")
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut during the backoff before a retry runs no second attempt`() = runTest {
        val agent = agent(steps("lookup")) {
            lookup(retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds), handler = {
                if (runs.incrementAndGet() == 1) {
                    reached.complete(Unit)
                    throw IllegalStateException("flaky")
                }
                "found x"
            })
        }

        assertEquals(IN_BACKOFF, cut("backoff") { agent.stream("go").collect { note(it) } })
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut while a retry is admitted again runs no second attempt`() = runTest {
        val agent = agent(steps("lookup")) {
            lookup(
                allow = {
                    if (admissions.incrementAndGet() == 2) barrier()
                    ToolDecision.Allow
                },
                retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds),
                handler = {
                    runs.incrementAndGet()
                    throw IllegalStateException("flaky")
                },
            )
        }

        assertEquals(AT_READMIT, cut("readmit") { agent.stream("go").collect { note(it) } })
        assertEquals(1, runs.get())
        assertEquals(2, admissions.get())
    }

    @Test
    fun `a run timeout while a write runs fails the run once and retries nothing`() = runTest {
        val agent = agent(steps("refund")) {
            timeout = 1.seconds
            refund {
                runs.incrementAndGet()
                hold.await()
                "refunded x"
            }
        }

        val failure = runCatching { agent.stream("go").collect { note(it) } }.exceptionOrNull()

        assertEquals(TIMED_OUT, normalized(transcript + describe(failure)))
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut while a run scope port write runs records it as unknown`() = runTest {
        val agent = agent(FakeModel.scripted("unused")) {
            refund {
                runs.incrementAndGet()
                barrier()
                "refunded x"
            }
        }
        val recorder = InterruptedWriteRecorder { call, result -> transcript += "recorded ${call.id} ${result.outcome}: ${result.text}" }

        val seen = cut("port write") {
            withContext(recorder) {
                agent.runScope(Unit) { tools.call(ToolCall("c1", "refund", arguments), step = 0, index = 0) }
            }
        }

        assertEquals(PORT_WRITE, seen)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut while a middleware settles a write that ran ends it unknown`() = runTest {
        val agent = agent(FakeModel.scripted("unused")) {
            refund()
            middleware {
                wrapToolCall { request, handler ->
                    val result = handler(request)
                    barrier()
                    result
                }
            }
        }

        val seen = cut("settle") {
            agent.runScope(Unit, events = { note(it) }) { tools.call(ToolCall("c1", "refund", arguments), step = 0, index = 0) }
        }

        assertEquals(IN_SETTLE, seen)
        assertEquals(1, runs.get())
    }

    @Test
    fun `a cut while the finish of a write is taken loses the result after the write ran`() = runTest {
        val agent = agent(FakeModel.scripted("unused")) { refund() }

        val seen = cut("finish") {
            agent.runScope(Unit, events = { event ->
                note(event)
                if (event is AgentEvent.ToolFinished) barrier()
            }) { tools.call(ToolCall("c1", "refund", arguments), step = 0, index = 0) }
        }

        assertEquals(AT_FINISH, seen)
        assertEquals(1, runs.get())
    }

    private companion object {
        val AT_GATE = lines(
            "started lookup",
            "failed CancellationException: cut at gate",
            "handlers after the cut: 0",
        )

        val IN_MIDDLEWARE = lines(
            "started lookup",
            "failed CancellationException: cut at middleware",
            "handlers after the cut: 0",
        )

        val AT_START_AWAIT = lines(
            "started refund",
            "failed CancellationException: cut at start await",
            "handlers after the cut: 0",
        )

        val AT_EMIT = lines(
            "started lookup",
            "failed CancellationException: cut at emit",
            "handlers after the cut: 0",
        )

        val AT_SEMAPHORE = lines(
            "started lookup",
            "failed CancellationException: cut at semaphore",
            "handlers after the cut: 0",
        )

        val AT_LEASE = lines(
            "failed CancellationException: cut at lease",
            "handlers after the cut: 0",
            "run Running, step Started",
        )

        val IN_BACKOFF = lines(
            "started lookup",
            "failed CancellationException: cut at backoff",
            "handlers after the cut: 0",
        )

        val AT_READMIT = lines(
            "started lookup",
            "failed CancellationException: cut at readmit",
            "handlers after the cut: 0",
        )

        val TIMED_OUT = lines(
            "started refund",
            "finished refund Unknown error=true: Error: Timed out after 1s (virtual time)",
            "failed KaitTimeoutException: KAIT-E103: Agent run timed out after 1s while tool 'refund' was still running (toolCallTimeout in createAgent { } bounds each attempt of a tool, as does a time limit inside the tool). A write was cut off, so its outcome is unknown and it may have taken effect: tool 'refund' with idempotency key 'refund:x'. Do not repeat it under another key; ask the other system by its idempotency key first. Raise timeout in createAgent { timeout = ... }, set timeout = null to disable it, or shorten the task.",
        )

        val PORT_WRITE = lines(
            "recorded c1 Unknown: Error: KAIT-E123: Tool 'refund' outcome is unknown for intent 'refund:x'. No result was recorded for this tool call, and it may have taken effect. Do not retry under a new identity; query or reconcile intent 'refund:x' first, and repeat the write under it only once the other system says that it did not take effect.",
            "failed CancellationException: cut at port write",
            "handlers after the cut: 0",
        )

        val IN_SETTLE = lines(
            "started refund",
            "finished refund Unknown error=true: Error: cut at settle",
            "failed CancellationException: cut at settle",
            "handlers after the cut: 0",
        )

        val AT_FINISH = lines(
            "started refund",
            "finished refund Completed error=false: refunded x",
            "failed CancellationException: cut at finish",
            "handlers after the cut: 0",
        )

        private fun lines(vararg lines: String): String = lines.joinToString("\n")
    }
}
