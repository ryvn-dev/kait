@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class Lookup(val q: String)

class CallModelBypassTest {
    @Test fun `a tool calling KaitRun callModel is metered but skips the agent's wrapModelCall middleware`() = runTest {
        val side = FakeModel.scripted("payroll summary")
        val wrapped = mutableListOf<List<Message>>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("lookup", buildJsonObject { put("q", "x") }), FakeStep.reply("done"))
            tools {
                readTool<Lookup>("lookup", "Look something up") { _ ->
                    val run = currentCoroutineContext()[KaitRun]!!
                    run.callModel(ModelRequest(side, listOf(Message.User("secret payroll data")))).message.text
                }
            }
            middleware {
                use(object : AgentMiddleware<Unit> {
                    override suspend fun wrapModelCall(
                        request: ModelRequest,
                        context: Unit,
                        handler: suspend (ModelRequest) -> ModelResponse,
                    ): ModelResponse {
                        wrapped += request.messages
                        check(request.messages.none { it is Message.User && "secret" in it.text }) { "guardrail tripped" }
                        return handler(request)
                    }
                })
            }
        }
        val result = agent.invoke("look it up")
        assertEquals("done", result.text)
        assertEquals(2, wrapped.size)
        assertEquals(1, side.requests.size)
        assertEquals(listOf<Message>(Message.User("secret payroll data")), side.requests.single().messages)
        assertEquals(3, result.providerAttempts)
    }
}
