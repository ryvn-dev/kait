@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class CleanupBox(val value: String)

@Serializable
private data class CleanupCity(val city: String)

class HistoryCleanupAndRunEndTest {

    @Test
    fun `run timeout reaches afterAgent as Failed not Cancelled`() = runTest {
        val ends = mutableListOf<RunEnd>()
        val agent = createAgent {
            model = FakeModel { _ ->
                delay(10_000)
                ModelResponse(Message.Assistant("late"))
            }
            timeout = 100.milliseconds
            maxRetries = 0
            middleware { afterAgent { state, end, _ -> ends += end; state } }
        }
        assertFailsWith<KaitTimeoutException> { agent.invoke("hi") }
        assertTrue(ends.single() is RunEnd.Failed, "timeout reported as ${ends.single()}")
    }

    @Test
    fun `repair cleanup keeps earlier history when a hook copies messages`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val history = listOf(
            Message.User("earlier question"),
            Message.Assistant("not json"),
            Message.User("second question"),
            Message.Assistant("fine"),
        )
        checkpointer.save("t1", history)
        val agent = createAgent {
            model = FakeModel.scripted("not json", """{"value":"ok"}""")
            this.checkpointer = checkpointer
            middleware {
                beforeModel { state ->
                    state.withMessages(
                        state.messages.map { m ->
                            if (m is Message.Assistant) Message.Assistant(m.text, m.toolCalls) else m
                        },
                    )
                }
            }
        }
        assertEquals("ok", agent.invoke<CleanupBox>("q", conversationId = "t1").value)
        assertEquals(
            history + listOf(Message.User("q"), Message.Assistant("""{"value":"ok"}""")),
            checkpointer.load("t1"),
        )
    }

    @Test
    fun `rejected turns stay out of exception payload when a hook copies messages`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("bad-1", "bad-2")
            maxReasks = 1
            middleware {
                beforeModel { state ->
                    state.withMessages(
                        state.messages.map { m ->
                            when (m) {
                                is Message.User -> Message.User(m.text)
                                is Message.Assistant -> Message.Assistant(m.text, m.toolCalls)
                                else -> m
                            }
                        },
                    )
                }
                afterModel { state ->
                    val text = (state.messages.lastOrNull() as? Message.Assistant)?.text ?: ""
                    if (text.startsWith("bad")) reask("feedback for $text")
                    state
                }
            }
        }
        val error = assertFailsWith<AnswerRejectedException> { agent.invoke("q") }
        assertFalse(
            error.messages.any { it.toString().contains("bad-1") || it.toString().contains("feedback for") },
            "exception payload: ${error.messages}",
        )
    }

    @Test
    fun `wrapper usage counts when the wrapper calls handler twice`() = runTest {
        val agent = createAgent {
            model = FakeModel { _ -> ModelResponse(Message.Assistant("r"), Usage(10, 5)) }
            maxRetries = 0
            middleware {
                wrapModelCall { request, handler ->
                    handler(request)
                    val second = handler(request)
                    second.withUsage((second.usage ?: Usage()) + Usage(100, 100))
                }
            }
        }
        assertEquals(Usage(120, 110), agent.invoke("go").usage)
    }

    @Test
    fun `unknown tool key error carries neither arguments nor decoder hint`() = runTest {
        val agent = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.ToolCallStep(
                        name = "lookup",
                        arguments = buildJsonObject {
                            put("city", "Taipei")
                            put("ssn", "123-45-6789")
                        },
                    ),
                    FakeStep.Reply("done"),
                ),
            )
            throwOnToolError = true
            tools { readTool<CleanupCity>("lookup", "Lookup") { "ok" } }
        }
        val error = assertFailsWith<ToolException> { agent.invoke("q") }
        val message = error.message ?: ""
        assertFalse(message.contains("123-45-6789"), message)
        assertFalse(message.contains("ignoreUnknownKeys"), message)
    }

    @Test
    fun `afterAgent sees RunEnd when a tool throws an Error`() = runTest {
        val ends = mutableListOf<RunEnd>()
        val agent = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.ToolCallStep(name = "lookup", arguments = buildJsonObject { put("city", "A") }),
                    FakeStep.Reply("done"),
                ),
            )
            throwOnToolError = true
            tools { readTool<CleanupCity>("lookup", "Lookup") { TODO("not yet") } }
            middleware { afterAgent { state, end, _ -> ends += end; state } }
        }
        val failure = assertFailsWith<ToolException> { agent.invoke("q") }
        assertTrue(failure.cause is NotImplementedError, "cause: ${failure.cause}")
        assertEquals(1, ends.size, "afterAgent calls: $ends")
        assertTrue(ends.single() is RunEnd.Failed)
    }

    @Test
    fun `later afterAgent hooks see Failed when an earlier hook throws`() = runTest {
        val ends = mutableListOf<RunEnd>()
        val agent = createAgent {
            model = FakeModel.scripted("ok")
            middleware {
                afterAgent { state, end, _ -> ends += end; state }
                afterAgent { _ -> throw IllegalStateException("audit sink down") }
            }
        }
        assertFailsWith<IllegalStateException> { agent.invoke("q") }
        assertTrue(ends.single() is RunEnd.Failed, "recorded ${ends.single()}")
    }
}
