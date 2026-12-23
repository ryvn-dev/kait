@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class Claim(val claim: String)

/**
 * A strategy written only against the raw ports: draft (streamed), critique with one tool round, revise (streamed).
 * It counts its own steps, as a strategy outside the loop must, and never calls invoke.
 */
private suspend fun KaitRunScope<Unit>.draftCritiqueRevise(task: String): String {
    var step = 0
    suspend fun streamed(prompt: String): String {
        val chunks = model.stream(ModelPortRequest(listOf(Message.User(prompt)))).toList()
        step++
        return chunks.joinToString("") { it.textDelta }
    }
    val draft = streamed("Draft: $task")
    val critiqueAsk = listOf(Message.User("Critique this draft: $draft"))
    val asked = model.complete(ModelPortRequest(critiqueAsk).withTools(tools.tools))
    val toolStep = step++
    val outputs = asked.message.toolCalls.mapIndexed { index, call ->
        val result = tools.call(call, toolStep, index)
        Message.ToolOutput(call.id, result.text, result.isError, call.name)
    }
    val critique = model.complete(ModelPortRequest(critiqueAsk + asked.message + outputs)).message.text
    step++
    return streamed("Revise '$draft' using: $critique")
}

private val houseStyle = Message.System("House style: plain words.")

/** A third-party policy: puts the house style in front of every model request. */
private class HouseStylePolicy : AgentMiddleware<Unit> {
    val calls = AtomicInteger()

    override suspend fun beforeModel(state: AgentState, context: Unit): AgentState {
        calls.incrementAndGet()
        return state.withMessages(listOf(houseStyle) + state.messages)
    }
}

class RawPortStrategyConformanceTest {
    private val claim = buildJsonObject { put("claim", "first draft") }
    private val checked = CopyOnWriteArrayList<String>()
    private val factChecks = AtomicInteger()
    private val starts = AtomicInteger()
    private val ends = CopyOnWriteArrayList<RunSummary>()
    private val events = CopyOnWriteArrayList<AgentEvent>()
    private val policy = HouseStylePolicy()

    private fun happyModel() = FakeModel.ofSteps(
        FakeStep.Reply("A first draft", usage = Usage(10, 4)).withChunks(listOf("A first", " draft")),
        FakeStep.ToolCallStep(id = "check-1", name = "fact_check", arguments = claim),
        FakeStep.Reply("Add a source.", usage = Usage(20, 3)),
        FakeStep.Reply("A sourced draft", usage = Usage(30, 4)).withChunks(listOf("A sourced", " draft")),
    )

    private fun agent(chat: FakeModel, settings: AgentBuilder<Unit>.() -> Unit = {}) = createAgent {
        model = chat
        tools {
            readTool<Claim>("fact_check", "Check a claim") { input ->
                factChecks.incrementAndGet()
                "unsupported: ${input.claim}"
            }
        }
        middleware {
            use(
                inputGuardrailMiddleware("no-secrets") { text ->
                    checked += text
                    if ("password" in text) GuardrailResult.Tripwire("contains password") else GuardrailResult.Pass
                },
            )
            use(policy)
            use(
                listenerMiddleware(
                    object : AgentListener<Unit> {
                        override suspend fun onRunStart(context: Unit) {
                            starts.incrementAndGet()
                        }

                        override suspend fun onRunEnd(run: RunSummary, context: Unit) {
                            ends += run
                        }
                    },
                ),
            )
        }
        settings()
    }

    @Test
    fun `the strategy streams tokens, runs every hook and listener boundary, and sends its events in order`() = runTest {
        val chat = happyModel()
        var scopeId = ""
        val answer = agent(chat).runScope(events = { events += it }) {
            scopeId = runId
            draftCritiqueRevise("a launch note")
        }
        assertEquals("A sourced draft", answer)
        assertEquals(
            listOf(
                AgentEvent.Token("A first"),
                AgentEvent.Token(" draft"),
                AgentEvent.ToolStarted("check-1", "fact_check", claim),
                AgentEvent.ToolFinished("check-1", "fact_check", "unsupported: first draft", isError = false),
                AgentEvent.Token("A sourced"),
                AgentEvent.Token(" draft"),
            ),
            events,
        )
        assertEquals((0L until 6L).toList(), events.map { it.sequence })
        assertTrue(events.all { it.runId == scopeId })
        assertEquals(4, policy.calls.get())
        assertEquals(List(4) { houseStyle }, chat.requests.map { it.messages.first() })
        assertEquals(listOf(0, 1, 2, 3), chat.requests.map { it.step })
        assertEquals(
            listOf("Draft: a launch note", "Critique this draft: A first draft", "Revise 'A first draft' using: Add a source."),
            checked,
        )
        assertEquals(1, factChecks.get())
        assertEquals(1, starts.get())
        val end = ends.single()
        assertEquals(scopeId, end.runId)
        assertEquals(4, end.steps)
        assertEquals(Usage(70, 16), end.usage)
        assertIs<RunEnd.Completed>(end.end)
    }

    @Test
    fun `the input guardrail stops the strategy before the model is called`() = runTest {
        val chat = happyModel()
        val tripped = assertFailsWith<GuardrailTripwireException> {
            agent(chat).runScope { draftCritiqueRevise("my password is hunter2") }
        }
        assertEquals("KAIT-E112", tripped.code)
        assertEquals(0, chat.requests.size)
        assertEquals(1, starts.get())
        assertIs<GuardrailTripwireException>(assertIs<RunEnd.Failed>(ends.single().end).error)
    }

    @Test
    fun `budget, deadline and provider attempt cap stop the strategy with their documented codes`() = runTest {
        val overBudget = happyModel()
        val budget = assertFailsWith<BudgetExceededException> {
            agent(overBudget) { middleware { use(budgetMiddleware(maxTokens = 20)) } }.runScope { draftCritiqueRevise("note") }
        }
        assertEquals("KAIT-E111", budget.code)
        assertEquals(2, overBudget.requests.size)
        assertEquals(0, factChecks.get())

        val hung = FakeModel { request ->
            if (request.step == 0) ModelResponse(Message.Assistant("A first draft")) else awaitCancellation()
        }
        val timeout = assertFailsWith<KaitTimeoutException> {
            agent(hung) { timeout = 5.seconds }.runScope { draftCritiqueRevise("note") }
        }
        assertEquals("KAIT-E103", timeout.code)
        assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(ends.last().end).error)

        val capped = happyModel()
        val limit = assertFailsWith<LimitExceededException> {
            agent(capped) { maxProviderAttempts = 2 }.runScope { draftCritiqueRevise("note") }
        }
        assertEquals("KAIT-E102", limit.code)
        assertEquals(2, capped.requests.size)
        assertEquals(1, factChecks.get())
    }

    @Test
    fun `cancelling the caller cancels the model call and ends the scope as Cancelled`() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val hanging = FakeModel { request ->
            if (request.step == 0) return@FakeModel ModelResponse(Message.Assistant("A first draft"))
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        val job = async { agent(hanging).runScope { draftCritiqueRevise("note") } }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertTrue(cancelled.isCompleted)
        assertEquals(RunEnd.Cancelled, ends.single().end)
    }

    @Test
    fun `cancelling the caller while a tool blocks its thread ends the strategy after that tool`() = runBlocking {
        val chat = happyModel()
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val blocking = agent(chat) {
            middleware {
                wrapToolCall { request, handler ->
                    handler(request).also {
                        entered.complete(Unit)
                        check(release.await(30, TimeUnit.SECONDS)) { "nobody released the tool" }
                    }
                }
            }
        }
        val job = async(Dispatchers.Default) { blocking.runScope { draftCritiqueRevise("note") } }
        withTimeout(30.seconds) { entered.await() }
        job.cancel()
        release.countDown()
        assertFailsWith<CancellationException> { job.await() }
        job.join()
        assertEquals(1, factChecks.get())
        assertEquals(2, chat.requests.size)
        assertEquals(RunEnd.Cancelled, ends.single().end)
    }
}
