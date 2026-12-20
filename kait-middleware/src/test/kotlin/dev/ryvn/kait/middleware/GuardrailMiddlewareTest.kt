@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.GuardrailStage
import dev.ryvn.kait.GuardrailTripwireException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GuardrailMiddlewareTest {

    private val city = buildJsonObject { put("city", "A") }

    private fun tripOn(word: String): suspend (String) -> GuardrailResult = { text ->
        if (word in text) GuardrailResult.Tripwire("contains $word") else GuardrailResult.Pass
    }

    @Test
    fun `passing input and output leave the result unchanged`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "lookup", arguments = city),
            FakeStep.reply("Done."),
        )
        val agent = createAgent {
            this.model = model
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(inputGuardrailMiddleware("input") { _ -> GuardrailResult.Pass })
                use(outputGuardrailMiddleware("output") { _ -> GuardrailResult.Pass })
            }
        }
        val result = agent.invoke("go")
        assertEquals("Done.", result.text)
        assertEquals(Usage(20, 10), result.usage)
        assertEquals(4, result.messages.size)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `context overload receives the run context`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent<RequestContext> {
            model = FakeModel.scripted("Hello.")
            middleware {
                use(inputGuardrailMiddleware("input") { _, context ->
                    seen += "input:${context.tenantId}"
                    GuardrailResult.Pass
                })
                use(outputGuardrailMiddleware("output") { _, context ->
                    seen += "output:${context.userId}"
                    GuardrailResult.Pass
                })
            }
        }
        agent.invoke("hi", context = RequestContext(userId = "u1", tenantId = "t1"))
        assertEquals(listOf("input:t1", "output:u1"), seen)
    }

    @Test
    fun `output check is skipped for responses that carry tool calls`() = runTest {
        val checked = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = city, text = "Checking."),
                FakeStep.reply("Done."),
            )
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(outputGuardrailMiddleware("output") { text ->
                    checked += text
                    GuardrailResult.Pass
                })
            }
        }
        agent.invoke("go")
        assertEquals(listOf("Done."), checked)
    }

    @Test
    fun `input tripwire throws before any model call`() = runTest {
        val model = FakeModel.scripted("unreachable")
        val agent = createAgent {
            this.model = model
            middleware { use(inputGuardrailMiddleware("no-secrets", tripOn("password"))) }
        }
        val error = assertFailsWith<GuardrailTripwireException> { agent.invoke("my password is hunter2") }
        assertEquals(0, model.requests.size)
        assertEquals(GuardrailStage.Input, error.stage)
        assertEquals("no-secrets", error.guardrail)
        assertEquals("contains password", error.reason)
        assertEquals(RunOutcome.Rejected, error.outcome)
    }

    @Test
    fun `input tripwire saves nothing to the checkpointer`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel.scripted("First answer.", "unreachable")
            this.checkpointer = checkpointer
            middleware { use(inputGuardrailMiddleware("no-secrets", tripOn("password"))) }
        }
        agent.invoke("hello", conversationId = "t1")
        val before = checkpointer.load("t1")
        assertFailsWith<GuardrailTripwireException> { agent.invoke("my password is hunter2", conversationId = "t1") }
        assertEquals(before, checkpointer.load("t1"))
        assertEquals(2, before.size)
    }

    @Test
    fun `output tripwire throws and is not retried`() = runTest {
        val model = FakeModel.scripted("the secret plan", "a clean answer")
        val agent = createAgent {
            this.model = model
            middleware { use(outputGuardrailMiddleware("no-secrets", tripOn("secret"))) }
        }
        val error = assertFailsWith<GuardrailTripwireException> { agent.invoke("go") }
        assertEquals(GuardrailStage.Output, error.stage)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `exception message does not contain the checked text`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("unreachable")
            middleware { use(inputGuardrailMiddleware("no-card-numbers", tripOn("4111"))) }
        }
        val error = assertFailsWith<GuardrailTripwireException> {
            agent.invoke("charge card 4111 1111 1111 1111 please")
        }
        val message = error.message!!
        assertFalse("1111" in message)
        assertFalse("charge card" in message)
        assertTrue("no-card-numbers" in message)
        assertTrue("input" in message)
    }

    @Test
    fun `exception thrown by the check propagates unchanged`() = runTest {
        val failure = IllegalStateException("checker unavailable")
        val agent = createAgent {
            model = FakeModel.scripted("Hello.")
            middleware { use(outputGuardrailMiddleware("output") { _ -> throw failure }) }
        }
        val error = assertFailsWith<IllegalStateException> { agent.invoke("go") }
        assertEquals("checker unavailable", error.message)
        assertTrue(error === failure || error.cause === failure)
    }

    @Test
    fun `cancellation inside a suspending check cancels the run`() = runTest {
        val model = FakeModel.scripted("unreachable")
        val agent = createAgent {
            this.model = model
            middleware {
                use(inputGuardrailMiddleware("slow") { _ ->
                    delay(10_000)
                    GuardrailResult.Pass
                })
            }
        }
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
            try {
                agent.invoke("go")
            } catch (e: Throwable) {
                failure.complete(e)
                throw e
            }
        }
        delay(1_000)
        job.cancelAndJoin()
        assertIs<CancellationException>(failure.await())
        assertEquals(0, model.requests.size)
    }

    @Test
    fun `two concurrent runs trip independently`() = runTest {
        val agent = createAgent {
            model = FakeModel { request ->
                delay(100)
                val task = request.messages.filterIsInstance<Message.User>().last().text
                ModelResponse(Message.Assistant("answer to $task"), Usage(1, 1))
            }
            middleware {
                use(inputGuardrailMiddleware("no-bad") { text ->
                    delay(100)
                    if ("bad" in text) GuardrailResult.Tripwire("bad input") else GuardrailResult.Pass
                })
            }
        }
        val bad = async { runCatching { agent.invoke("bad request") } }
        val good = async { agent.invoke("good request") }
        assertEquals("answer to good request", good.await().text)
        val error = assertIs<GuardrailTripwireException>(bad.await().exceptionOrNull())
        assertEquals("bad input", error.reason)
    }

    @Test
    fun `stream delivers tokens then fails on an output tripwire without Completed`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.replyChunks("the", " secret", " plan"))
            middleware { use(outputGuardrailMiddleware("no-secrets", tripOn("secret"))) }
        }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<GuardrailTripwireException> {
            agent.stream("go").collect { events += it }
        }
        assertEquals(GuardrailStage.Output, error.stage)
        assertEquals(
            listOf<AgentEvent>(AgentEvent.Token("the"), AgentEvent.Token(" secret"), AgentEvent.Token(" plan")),
            events,
        )
    }

    @Test
    fun `stream with streamOnlyAcceptedText sends no token before an output tripwire`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.replyChunks("the", " secret", " plan"))
            streamOnlyAcceptedText = true
            middleware { use(outputGuardrailMiddleware("no-secrets", tripOn("secret"))) }
        }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<GuardrailTripwireException> {
            agent.stream("go").collect { events += it }
        }
        assertEquals(GuardrailStage.Output, error.stage)
        assertTrue(events.none { it is AgentEvent.Token }, "blocked text must not stream: $events")
    }
}
