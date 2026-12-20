@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

private fun Message.label(): String = when (this) {
    is Message.System -> "S:$text"
    is Message.User -> "U:$text"
    is Message.Assistant -> "A:$text"
    is Message.ToolOutput -> "T:$text"
}

private fun AgentState.labels(): List<String> = messages.map { it.label() }

/** Records every agent-level hook with the state and run id it saw. */
private class HookRecorder(private val name: String, private val log: MutableList<String>) : AgentMiddleware<Unit> {
    val runIds = CopyOnWriteArrayList<String>()
    val starts = CopyOnWriteArrayList<AgentState>()
    val beforeModels = CopyOnWriteArrayList<AgentState>()
    val afterModels = CopyOnWriteArrayList<AgentState>()
    val lasts = CopyOnWriteArrayList<AgentState>()
    val ends = CopyOnWriteArrayList<RunEnd>()

    private suspend fun runId(): String = currentCoroutineContext()[KaitRun]?.runId ?: ""

    override suspend fun beforeAgent(state: AgentState, context: Unit): AgentState {
        log += "$name:beforeAgent"
        runIds += runId()
        starts += state
        return state
    }

    override suspend fun beforeModel(state: AgentState, context: Unit): AgentState {
        log += "$name:beforeModel:${state.step}"
        beforeModels += state
        return state
    }

    override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: Unit): AgentState {
        log += "$name:afterModel:${state.step}"
        afterModels += state
        return state
    }

    override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState {
        log += "$name:afterAgent"
        runIds += runId()
        lasts += state
        ends += end
        return state
    }
}

private fun ask(vararg messages: Message) = ModelPortRequest(messages.toList())

/** A failure coroutines never copy when rethrowing it, so the caller gets the instance the hooks saw. */
private class Boom(message: String) : RuntimeException(message), CopyableThrowable<Boom> {
    override fun createCopy(): Boom? = null
}

class RunScopeHooksTest {
    private val log = CopyOnWriteArrayList<String>()

    @Test
    fun `beforeAgent runs once when the scope starts and afterAgent once when it ends, in the loop's order`() = runTest {
        val first = HookRecorder("A", log)
        val second = HookRecorder("B", log)
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply("one", usage = Usage(3, 1)),
                FakeStep.Reply("two", usage = Usage(5, 2)),
            )
            middleware {
                use(first)
                use(second)
            }
        }
        var scopeId = ""
        agent.runScope {
            scopeId = runId
            log += "block"
            model.ask("one")
            model.stream(ask(Message.User("two"))).toList()
        }
        assertEquals(
            listOf(
                "A:beforeAgent", "B:beforeAgent", "block",
                "A:beforeModel:0", "B:beforeModel:0", "B:afterModel:0", "A:afterModel:0",
                "A:beforeModel:1", "B:beforeModel:1", "B:afterModel:1", "A:afterModel:1",
                "B:afterAgent", "A:afterAgent",
            ),
            log,
        )
        assertEquals(listOf(scopeId, scopeId), first.runIds)
        val start = first.starts.single()
        assertEquals(emptyList(), start.messages)
        assertEquals(0, start.step)
        assertEquals(Usage(), start.usage)
        val last = first.lasts.single()
        assertEquals(emptyList(), last.messages)
        assertEquals(2, last.step)
        assertEquals(Usage(8, 3), last.usage)
        val result = assertIs<RunEnd.Completed>(first.ends.single()).result
        assertEquals(scopeId, result.runId)
        assertEquals("", result.text)
        assertEquals(emptyList(), result.messages)
        assertEquals(Usage(8, 3), result.usage)
        assertEquals(FinishReason.Stop, result.finishReason)
        assertEquals(2, result.providerAttempts)
    }

    @Test
    fun `beforeModel and afterModel see the port request, the call's step and the scope usage so far`() = runTest {
        val recorder = HookRecorder("A", log)
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply("first", usage = Usage(3, 1)),
                FakeStep.Reply("second", usage = Usage(5, 2)),
            )
            middleware { use(recorder) }
        }
        agent.runScope {
            model.ask("one")
            model.stream(ask(Message.User("two"), Message.Assistant("prior"), Message.User("three"))).toList()
        }
        assertEquals(
            listOf(listOf("U:one"), listOf("U:two", "A:prior", "U:three")),
            recorder.beforeModels.map { it.labels() },
        )
        assertEquals(listOf(0, 1), recorder.beforeModels.map { it.step })
        assertEquals(listOf(Usage(), Usage(3, 1)), recorder.beforeModels.map { it.usage })
        assertEquals(
            listOf(listOf("U:one", "A:first"), listOf("U:two", "A:prior", "U:three", "A:second")),
            recorder.afterModels.map { it.labels() },
        )
        assertEquals(listOf(0, 1), recorder.afterModels.map { it.step })
        assertEquals(listOf(Usage(3, 1), Usage(8, 3)), recorder.afterModels.map { it.usage })
    }

    @Test
    fun `beforeModel shapes the request a port call sends, and a throwing beforeModel stops it before the model`() = runTest {
        val fake = FakeModel.scripted("hi")
        val agent = createAgent {
            model = fake
            middleware {
                beforeModel { state -> state.withMessages(listOf(Message.System("policy")) + state.messages) }
                beforeModel { state ->
                    check(state.messages.none { it is Message.User && "secret" in it.text }) { "blocked by policy" }
                    state
                }
            }
        }
        agent.runScope {
            assertEquals("hi", model.ask("hello").message.text)
            val blocked = assertFailsWith<IllegalStateException> { model.ask("the secret") }
            assertEquals("blocked by policy", blocked.message)
        }
        assertEquals(listOf(listOf("S:policy", "U:hello")), fake.requests.map { it.messages.map { m -> m.label() } })
    }

    @Test
    fun `afterModel rewrites the answer a port call returns, and a stream sends the rewrite only under streamOnlyAcceptedText`() = runTest {
        fun agent(acceptedOnly: Boolean) = createAgent {
            model = FakeModel.scripted("hello", "hello")
            streamOnlyAcceptedText = acceptedOnly
            middleware {
                afterModel { state ->
                    val answer = state.messages.last() as Message.Assistant
                    state.withMessages(state.messages.dropLast(1) + Message.Assistant(answer.text.uppercase()))
                }
            }
        }
        agent(acceptedOnly = false).runScope {
            assertEquals("HELLO", model.ask("hi").message.text)
            assertEquals(listOf("hello", ""), model.stream(ask(Message.User("hi"))).toList().map { it.textDelta })
        }
        agent(acceptedOnly = true).runScope {
            model.ask("hi")
            assertEquals(listOf("HELLO", ""), model.stream(ask(Message.User("hi"))).toList().map { it.textDelta })
        }
    }

    @Test
    fun `reask in afterModel asks again in the same port call and step, and maxReasks ends it with AnswerRejectedException`() = runTest {
        val fake = FakeModel.scripted("bad", "good", "bad", "bad")
        val beforeModels = CopyOnWriteArrayList<List<String>>()
        val agent = createAgent {
            model = fake
            maxReasks = 1
            middleware {
                beforeModel { state -> state.also { beforeModels += it.labels() } }
                afterModel { state ->
                    if ((state.messages.last() as Message.Assistant).text == "bad") reask("Be good.")
                    state
                }
            }
        }
        agent.runScope {
            assertEquals("good", model.ask("q").message.text)
            val rejected = assertFailsWith<AnswerRejectedException> { model.ask("q2") }
            assertEquals("Be good.", rejected.feedback)
            assertEquals(2, rejected.attempts)
            assertEquals("KAIT-E121", rejected.code)
        }
        assertEquals(listOf(0, 0, 1, 1), fake.requests.map { it.step })
        assertEquals(listOf("U:q", "A:bad", "U:Be good."), fake.requests[1].messages.map { it.label() })
        assertEquals(fake.requests.map { it.messages.map { m -> m.label() } }, beforeModels)
    }

    @Test
    fun `reask on a streamed port call is KAIT-E122 once text was sent, and asks again under streamOnlyAcceptedText`() = runTest {
        fun agent(acceptedOnly: Boolean, fake: FakeModel) = createAgent {
            model = fake
            streamOnlyAcceptedText = acceptedOnly
            middleware {
                afterModel { state ->
                    if ((state.messages.last() as Message.Assistant).text == "bad") reask("Be good.")
                    state
                }
            }
        }
        val sent = FakeModel.scripted("bad", "good")
        agent(acceptedOnly = false, sent).runScope {
            val misuse = assertFailsWith<KaitConfigurationException> { model.stream(ask(Message.User("q"))).toList() }
            assertEquals("KAIT-E122", misuse.code)
        }
        assertEquals(1, sent.requests.size)
        val held = FakeModel.scripted("bad", "good")
        agent(acceptedOnly = true, held).runScope {
            assertEquals(listOf("good", ""), model.stream(ask(Message.User("q"))).toList().map { it.textDelta })
        }
        assertEquals(2, held.requests.size)
    }

    @Test
    fun `afterModel that blanks the answer of a port call is KAIT-E122`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hello")
            middleware { afterModel { state -> state.withMessages(state.messages.dropLast(1)) } }
        }
        agent.runScope {
            assertEquals("KAIT-E122", assertFailsWith<KaitConfigurationException> { model.ask("hi") }.code)
        }
    }

    @Test
    fun `a refused port call returns the refusal without running afterModel`() = runTest {
        val recorder = HookRecorder("A", log)
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.Reply("").withRefusal("no"))
            middleware { use(recorder) }
        }
        agent.runScope { assertEquals("no", model.ask("hi").refusal) }
        assertEquals(listOf("A:beforeAgent", "A:beforeModel:0", "A:afterAgent"), log)
    }

    @Test
    fun `a failing block, a cancelled caller and an expired scope deadline reach afterAgent as Failed, Cancelled and a timeout`() = runTest {
        val failed = HookRecorder("A", log)
        val error = assertFailsWith<Boom> {
            createAgent { model = FakeModel.scripted(); middleware { use(failed) } }.runScope { throw Boom("boom") }
        }
        assertEquals(error, assertIs<RunEnd.Failed>(failed.ends.single()).error)

        val cancelled = HookRecorder("B", log)
        val started = CompletableDeferred<Unit>()
        val job = async {
            createAgent { model = FakeModel.scripted(); middleware { use(cancelled) } }.runScope {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        started.await()
        job.cancel()
        assertFailsWith<kotlinx.coroutines.CancellationException> { job.await() }
        assertEquals(RunEnd.Cancelled, cancelled.ends.single())

        val timedOut = HookRecorder("C", log)
        val bounded = createAgent {
            model = FakeModel.scripted()
            timeout = 5.seconds
            middleware { use(timedOut) }
        }
        assertFailsWith<KaitTimeoutException> { bounded.runScope { awaitCancellation() } }
        assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(timedOut.ends.single()).error)
    }

    @Test
    fun `a failing beforeAgent skips the block and every afterAgent still sees the failure`() = runTest {
        val recorder = HookRecorder("A", log)
        val agent = createAgent {
            model = FakeModel.scripted()
            middleware {
                beforeAgent { _ -> throw Boom("not today") }
                use(recorder)
            }
        }
        var ran = false
        val error = assertFailsWith<Boom> { agent.runScope { ran = true } }
        assertFalse(ran)
        assertEquals("not today", error.message)
        assertEquals(listOf("A:afterAgent"), log)
        assertEquals(error, assertIs<RunEnd.Failed>(recorder.ends.single()).error)
    }

    @Test
    fun `an afterAgent failure fails a completed scope and is suppressed into a failed one`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted()
            middleware { afterAgent { _, _, _ -> throw Boom("cleanup broke") } }
        }
        val completed = assertFailsWith<Boom> { agent.runScope { "ok" } }
        assertEquals("cleanup broke", completed.message)
        val failed = assertFailsWith<Boom> { agent.runScope { throw Boom("boom") } }
        assertEquals("boom", failed.message)
        assertEquals(listOf("cleanup broke"), failed.suppressed.map { it.message })
    }

    @Test
    fun `a scope has no conversation, so state a beforeAgent or afterAgent hook returns is not used`() = runTest {
        val fake = FakeModel.scripted("hi")
        val seen = CopyOnWriteArrayList<String>()
        val agent = createAgent {
            model = fake
            middleware {
                beforeAgent { state -> seen += "before${state.labels()}"; state.withMessages(listOf(Message.User("injected"))) }
                afterAgent { state -> seen += "after${state.labels()}"; state.withMessages(listOf(Message.Assistant("replaced"))) }
            }
        }
        assertEquals("hi", agent.runScope { model.ask("hello").message.text })
        assertEquals(listOf("U:hello"), fake.requests.single().messages.map { it.label() })
        assertEquals(listOf("before[]", "after[]"), seen)
    }

    @Test
    fun `child scopes run their own beforeAgent and afterAgent under the child run id and share usage, steps and the deadline`() = runTest {
        val recorder = HookRecorder("A", log)
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.Reply("a", usage = Usage(3, 1)), FakeStep.Reply("b", usage = Usage(5, 2)))
            middleware { use(recorder) }
        }
        var root = ""
        var child = ""
        agent.runScope {
            root = runId
            model.ask("a")
            childScope {
                child = runId
                model.ask("b")
            }
        }
        assertEquals(
            listOf(
                "A:beforeAgent", "A:beforeModel:0", "A:afterModel:0",
                "A:beforeAgent", "A:beforeModel:1", "A:afterModel:1", "A:afterAgent",
                "A:afterAgent",
            ),
            log,
        )
        assertEquals(listOf(root, child, child, root), recorder.runIds)
        assertEquals(listOf(0, 1), recorder.starts.map { it.step })
        assertEquals(listOf(Usage(), Usage(3, 1)), recorder.starts.map { it.usage })
        val (childEnd, rootEnd) = recorder.ends.map { assertIs<RunEnd.Completed>(it).result }
        assertEquals(child, childEnd.runId)
        assertEquals(root, rootEnd.runId)
        assertEquals(listOf(Usage(8, 3), Usage(8, 3)), listOf(childEnd.usage, rootEnd.usage))
        assertEquals(listOf(2, 2), listOf(childEnd.providerAttempts, rootEnd.providerAttempts))
        assertEquals(listOf(2, 2), recorder.lasts.map { it.step })

        val bounded = HookRecorder("B", log)
        val deadline = createAgent {
            model = FakeModel.scripted()
            timeout = 5.seconds
            middleware { use(bounded) }
        }
        assertFailsWith<KaitTimeoutException> { deadline.runScope { childScope { awaitCancellation() } } }
        assertEquals(2, bounded.ends.size)
        bounded.ends.forEach { assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(it).error) }
    }
}
