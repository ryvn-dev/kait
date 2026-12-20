@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReaskTest {
    private fun rejecting(text: String, feedback: String = "try again") =
        createAgent {
            model = FakeModel.scripted(text, "good")
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer?.text == text) reask(feedback)
                    state
                }
            }
        }

    @Test
    fun `reask asks again and returns the second answer`() = runTest {
        val model = FakeModel.scripted("bad", "good")
        val agent = createAgent {
            this.model = model
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("shorter")
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
        assertEquals(2, model.requests.size)
        assertEquals(
            listOf(Message.Assistant("bad"), Message.User("shorter")),
            model.requests[1].messages.takeLast(2),
        )
    }

    @Test
    fun `rejected answer and feedback are absent from result and saved history`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel.scripted("bad", "good")
            this.checkpointer = checkpointer
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("shorter")
                    }
                    state
                }
            }
        }
        val result = agent.invoke("q", conversationId = "t1")
        assertFalse(result.messages.any { it is Message.Assistant && it.text == "bad" })
        assertFalse(result.messages.any { it is Message.User && it.text == "shorter" })
        val saved = checkpointer.load("t1")
        assertFalse(saved.any { it is Message.Assistant && it.text == "bad" })
        assertFalse(saved.any { it is Message.User && it.text == "shorter" })
    }

    @Test
    fun `feedback is still sent in later steps of the same run`() = runTest {
        var executions = 0
        val model = FakeModel.ofSteps(
            FakeStep.reply("bad"),
            FakeStep.toolCall("lookup"),
            FakeStep.reply("good"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<LookupInput>("lookup", "Lookup") { _, _ -> executions++; "found" }
            }
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("use the tool")
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
        assertEquals(1, executions)
        assertTrue(model.requests[2].messages.any { it is Message.User && it.text == "use the tool" })
    }

    @Test
    fun `tool calls on a rejected answer never run`() = runTest {
        var executions = 0
        var wrapCalls = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup"),
            FakeStep.reply("ok"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<LookupInput>("lookup", "Lookup") { _, _ -> executions++; "found" }
            }
            middleware {
                wrapToolCall { request, handler -> wrapCalls++; handler(request) }
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer != null && answer.toolCalls.isNotEmpty()) reask("do not call tools")
                    state
                }
            }
        }
        assertEquals("ok", agent.invoke("q").text)
        assertEquals(0, executions)
        assertEquals(0, wrapCalls)
        val sent = model.requests[1].messages
        val notExecuted = sent.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(notExecuted.isError)
        assertTrue(notExecuted.text.contains("Not executed"))
        assertEquals("lookup", notExecuted.toolName)
        assertTrue(sent.indexOf(notExecuted) < sent.indexOf(Message.User("do not call tools")))
    }

    @Test
    fun `a tool that completed before the re-ask runs once`() = runTest {
        var executions = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup"),
            FakeStep.reply("bad"),
            FakeStep.reply("good"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<LookupInput>("lookup", "Lookup") { _, _ -> executions++; "found" }
            }
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
        assertEquals(1, executions)
        assertTrue(
            model.requests[2].messages.any { it is Message.ToolOutput && it.text == "found" },
        )
    }

    @Test
    fun `always rejecting stops after 1 plus maxReasks calls`() = runTest {
        val model = FakeModel.scripted("bad", "bad", "bad", "bad")
        val agent = createAgent {
            this.model = model
            middleware {
                afterModel { state -> reask("no") }
            }
        }
        val error = assertFailsWith<AnswerRejectedException> { agent.invoke("q") }
        assertEquals(3, model.requests.size)
        assertEquals(3, error.attempts)
        assertEquals("no", error.feedback)
        assertEquals("KAIT-E121", error.code)
        assertEquals(RunOutcome.InvalidOutput, error.outcome)
    }

    @Test
    fun `exhausted reask payload strips rejected turns and keeps feedback off the message`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad one", "bad two")
            maxReasks = 1
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer?.text?.startsWith("bad") == true) reask("feedback-secret")
                    state
                }
            }
        }
        val error = assertFailsWith<AnswerRejectedException> { agent.invoke("q") }
        assertEquals("feedback-secret", error.feedback)
        assertFalse("feedback-secret" in error.message!!, error.message)
        assertEquals(listOf(Message.User("q")), error.messages)
    }

    @Test
    fun `max steps payload strips rejected turns`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad one", "bad two")
            maxSteps = 2
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer?.text?.startsWith("bad") == true) reask("again")
                    state
                }
            }
        }
        val error = assertFailsWith<MaxStepsExceededException> { agent.invoke("q") }
        assertEquals(listOf(Message.User("q")), error.messages)
    }

    @Test
    fun `reask control flow carries no stack trace or suppression`() = runTest {
        val captured = mutableListOf<Throwable>()
        val agent = createAgent {
            model = FakeModel.scripted("bad one", "bad two", "good")
            middleware {
                afterModel { state ->
                    val answer = state.messages.lastOrNull() as? Message.Assistant
                    if (answer?.text?.startsWith("bad") == true) {
                        runCatching { reask("again") }
                            .exceptionOrNull()?.let { captured += it }
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
        assertEquals(2, captured.size)
        assertTrue(captured[0] !== captured[1])
        for (error in captured) {
            assertTrue(error.stackTrace.isEmpty(), error.stackTrace.contentToString())
            error.addSuppressed(RuntimeException("late"))
            assertTrue(error.suppressed.isEmpty())
        }
    }

    @Test
    fun `maxReasks zero fails on the first reask`() = runTest {
        val model = FakeModel.scripted("bad", "good")
        val agent = createAgent {
            this.model = model
            maxReasks = 0
            middleware {
                afterModel { state -> reask("no") }
            }
        }
        assertFailsWith<AnswerRejectedException> { agent.invoke("q") }
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `a re-ask costs a step`() = runTest {
        val oneStep = createAgent {
            model = FakeModel.scripted("bad", "good")
            maxSteps = 1
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        assertFailsWith<MaxStepsExceededException> { oneStep.invoke("q") }

        val model = FakeModel.scripted("bad", "good")
        val twoSteps = createAgent {
            this.model = model
            maxSteps = 2
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        assertEquals("good", twoSteps.invoke("q").text)
        assertEquals(listOf(0, 1), model.requests.map { it.step })
    }

    @Test
    fun `rejected attempts count in usage and budget runs before re-ask`() = runTest {
        val agent = rejecting("bad")
        assertEquals(Usage(20, 10), agent.invoke("q").usage)

        val model = FakeModel.scripted("bad", "good")
        val budgeted = createAgent {
            this.model = model
            middleware {
                use(budgetMiddleware(maxTokens = 15))
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        assertFailsWith<BudgetExceededException> { budgeted.invoke("q") }
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `typed output re-asks and repairs add`() = runTest {
        val model = FakeModel.scripted("bad", "not json", """{"value":"ok"}""")
        val agent = createAgent {
            this.model = model
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("json please")
                    }
                    state
                }
            }
        }
        assertEquals(Box("ok"), agent.invoke<Box>("q"))
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `provider failure during a re-ask is retried inside that call`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.reply("bad"),
            FakeStep.error(RateLimitException()),
            FakeStep.reply("good"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 1
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        val result = agent.invoke("q")
        assertEquals("good", result.text)
        assertEquals(3, result.providerAttempts)
    }

    @Test
    fun `two rejecting guards last registered wins`() = runTest {
        var firstCalls = 0
        val model = FakeModel.scripted("bad", "good")
        val agent = createAgent {
            this.model = model
            middleware {
                afterModel { state ->
                    firstCalls++
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("first")
                    }
                    state
                }
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("second")
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
        assertEquals(Message.User("second"), model.requests[1].messages.last())
        assertEquals(1, firstCalls)
    }

    @Test
    fun `appended user message without reask fails and names reask`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad")
            middleware {
                afterModel { state ->
                    state.withMessages(state.messages + Message.User("try again"))
                }
            }
        }
        val error = assertFailsWith<KaitConfigurationException> { agent.invoke("q") }
        assertEquals("KAIT-E122", error.code)
        assertTrue(error.message.orEmpty().contains("reask"))
    }

    @Test
    fun `at the bound nothing is saved`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        checkpointer.save("t1", listOf(Message.User("earlier"), Message.Assistant("hi")))
        val agent = createAgent {
            model = FakeModel.scripted("bad", "bad", "bad")
            this.checkpointer = checkpointer
            middleware {
                afterModel { state -> reask("no") }
            }
        }
        assertFailsWith<AnswerRejectedException> { agent.invoke("q", conversationId = "t1") }
        assertEquals(
            listOf(Message.User("earlier"), Message.Assistant("hi")),
            checkpointer.load("t1"),
        )
    }

    @Test
    fun `afterAgent sees cleaned transcript and runs once on failure`() = runTest {
        val seen = mutableListOf<List<Message>>()
        val agent = createAgent {
            model = FakeModel.scripted("bad", "good")
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
                afterAgent { state -> seen += state.messages; state }
            }
        }
        agent.invoke("q")
        assertEquals(1, seen.size)
        assertFalse(seen.single().any { it is Message.Assistant && it.text == "bad" })

        val failingSeen = mutableListOf<List<Message>>()
        val failing = createAgent {
            model = FakeModel.scripted("bad", "bad", "bad")
            middleware {
                afterModel { state -> reask("no") }
                afterAgent { state -> failingSeen += state.messages; state }
            }
        }
        assertFailsWith<AnswerRejectedException> { failing.invoke("q") }
        assertEquals(1, failingSeen.size)
    }

    @Test
    fun `reask inside runCatching still re-asks and misuse fails`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad", "good")
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        runCatching { reask("again") }
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)

        val blank = createAgent {
            model = FakeModel.scripted("bad")
            middleware {
                afterModel { state -> runCatching { reask(" ") }; state }
            }
        }
        assertFailsWith<KaitConfigurationException> { blank.invoke("q") }

        var stale: ModelTurn? = null
        val storing = createAgent {
            model = FakeModel.scripted("ok")
            middleware {
                afterModel { state -> stale = this; state }
            }
        }
        storing.invoke("q")
        assertFailsWith<Exception> { stale!!.reask("late") }
    }

    @Test
    fun `plain afterModel lambda still compiles and runs`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("ok")
            middleware {
                afterModel { state -> state }
            }
        }
        assertEquals("ok", agent.invoke("q").text)
    }
}

class ReaskStreamTest {
    @Test
    fun `stream without the property fails with E122 naming it`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad", "good")
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.stream("q").toList()
        }
        assertEquals("KAIT-E122", error.code)
        assertTrue(error.message.orEmpty().contains("streamOnlyAcceptedText"))
    }

    @Test
    fun `stream with the property holds rejected text`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply("bad", chunks = listOf("ba", "d")),
                FakeStep.Reply("good", chunks = listOf("go", "od")),
            )
            streamOnlyAcceptedText = true
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        val events = agent.stream("q").toList()
        val tokens = events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text }
        assertEquals("good", tokens)
        assertEquals("good", events.filterIsInstance<AgentEvent.Completed>().single().text)
    }

    @Test
    fun `stream with the property carries redacted text`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("secret answer")
            streamOnlyAcceptedText = true
            middleware {
                afterModel { state ->
                    state.withMessages(
                        state.messages.map {
                            if (it is Message.Assistant) Message.Assistant("redacted") else it
                        },
                    )
                }
            }
        }
        val events = agent.stream("q").toList()
        assertEquals(
            "redacted",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
    }

    @Test
    fun `stream with the property keeps tool events live and in order`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup"),
                FakeStep.reply("bad"),
                FakeStep.reply("good"),
            )
            streamOnlyAcceptedText = true
            tools {
                readTool<LookupInput>("lookup", "Lookup") { _, _ -> "found" }
            }
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        val events = agent.stream("q").toList()
        val kinds = events.map {
            when (it) {
                is AgentEvent.ToolStarted -> "started"
                is AgentEvent.ToolFinished -> "finished"
                is AgentEvent.Token -> "token:${it.text}"
                is AgentEvent.Completed -> "completed"
                else -> "other"
            }
        }
        assertEquals(listOf("started", "finished", "token:good", "completed"), kinds)
    }

    @Test
    fun `stream with the property sends only the answer wrapModelCall returns`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.Reply("rejected answer", chunks = listOf("rejected ", "answer")),
            FakeStep.Reply("better answer", chunks = listOf("better ", "answer")),
        )
        val agent = createAgent {
            this.model = model
            streamOnlyAcceptedText = true
            middleware {
                wrapModelCall { request, handler ->
                    val first = handler(request)
                    if (first.message.text == "rejected answer") handler(request) else first
                }
            }
        }
        val events = agent.stream("q").toList()
        assertEquals(2, model.requests.size)
        assertEquals(
            "better answer",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
        assertEquals("better answer", events.filterIsInstance<AgentEvent.Completed>().single().text)
    }

    @Test
    fun `invoke is unaffected by the property`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad", "good")
            streamOnlyAcceptedText = true
            middleware {
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("again")
                    }
                    state
                }
            }
        }
        assertEquals("good", agent.invoke("q").text)
    }
}

@Serializable
private data class LookupInput(val q: String = "")

@Serializable
private data class Box(val value: String)
