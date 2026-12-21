package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

data class RequestContext(val userId: String, val tenantId: String)

@Serializable
data class AccountInput(val accountId: String)

class ContextTest {

    @Test
    fun `context reaches tools and hooks`() = runTest {
        val seen = mutableListOf<String>()
        val agent = createAgent<RequestContext> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("accountId", "a1") }),
                FakeStep.reply("Done."),
            )
            tools {
                readTool<AccountInput>("lookup", "Look up an account") { input, context ->
                    seen += "tool:${context.userId}:${context.tenantId}:${input.accountId}"
                    "account for ${context.userId}"
                }
            }
            middleware {
                beforeAgent { state, context ->
                    seen += "beforeAgent:${context.userId}"
                    state
                }
                wrapToolCall { request, context, handler ->
                    seen += "wrapToolCall:${context.tenantId}:${request.name}"
                    handler(request)
                }
                afterAgent { state, context ->
                    seen += "afterAgent:${context.userId}"
                    state
                }
            }
        }
        val result = agent.invoke("Look up a1", context = RequestContext("u1", "t1"))
        assertEquals("Done.", result.text)
        assertEquals(
            listOf(
                "beforeAgent:u1",
                "wrapToolCall:t1:lookup",
                "tool:u1:t1:a1",
                "afterAgent:u1",
            ),
            seen,
        )
    }

    @Test
    fun `concurrent runs with different contexts do not leak`() = runTest {
        val agent = createAgent<RequestContext> {
            model = FakeModel { request ->
                val last = request.messages.last()
                if (last is Message.ToolOutput) {
                    ModelResponse(Message.Assistant(last.text), Usage(), FinishReason.Stop)
                } else {
                    ModelResponse(
                        Message.Assistant(
                            "",
                            listOf(
                                ToolCall(
                                    "call_1",
                                    "whoami",
                                    buildJsonObject { put("accountId", "a1") },
                                ),
                            ),
                        ),
                        Usage(),
                        FinishReason.ToolCalls,
                    )
                }
            }
            tools {
                readTool<AccountInput>("whoami", "Report the caller") { _, context ->
                    delay(100)
                    "user=${context.userId} tenant=${context.tenantId}"
                }
            }
        }
        val results = (1..20).map { i ->
            async {
                agent.invoke("Who am I?", context = RequestContext("u$i", "t$i")).text
            }
        }.awaitAll()
        results.forEachIndexed { index, text ->
            assertEquals("user=u${index + 1} tenant=t${index + 1}", text)
        }
    }

    @Test
    fun `context is not stored in history`() = runTest {
        val memory = InMemoryCheckpointer()
        val agent = createAgent<RequestContext> {
            model = FakeModel.scripted("Hello.")
            checkpointer = memory
        }
        agent.invoke("Hi", RequestContext("secret-user", "t1"), conversationId = "thread-1")
        val history = memory.load("thread-1")
        assertTrue(history.none { it.toString().contains("secret-user") })
    }

    @Test
    fun `on an Agent of String the second positional argument is the context and the third the conversation id`() = runTest {
        val contexts = mutableListOf<String>()
        val agent = createAgent<String> {
            model = FakeModel { request ->
                val turns = request.messages.count { it is Message.User }
                ModelResponse(Message.Assistant("turn $turns"), Usage(), FinishReason.Stop)
            }
            checkpointer = InMemoryCheckpointer()
            systemPrompt { context, _ -> context.also { contexts += it } }
        }
        assertEquals("turn 1", agent.invoke("first", "ctx-a", "conv-1").text)
        assertEquals("turn 2", agent.invoke("second", "ctx-b", "conv-1").text)
        assertEquals("turn 1", agent.invoke("stateless", "ctx-c").text)
        val streamed = agent.stream("third", "ctx-d", "conv-1").last()
        assertEquals("turn 3", (streamed as AgentEvent.Completed).text)
        assertEquals(listOf("ctx-a", "ctx-b", "ctx-c", "ctx-d"), contexts)
    }
}
