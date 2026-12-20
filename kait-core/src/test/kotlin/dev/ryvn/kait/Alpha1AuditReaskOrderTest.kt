@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class AuditLookupInput(val q: String = "")

class Alpha1AuditReaskOrderTest {

    private suspend fun thirdRequest(copyMessages: Boolean): List<String> {
        val model = FakeModel.ofSteps(
            FakeStep.reply("bad"),
            FakeStep.toolCall("lookup"),
            FakeStep.reply("good"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            tools {
                readTool<AuditLookupInput>("lookup", "Look it up") { "found" }
            }
            middleware {
                beforeModel { state ->
                    if (!copyMessages) return@beforeModel state
                    state.withMessages(state.messages.map { message ->
                        when (message) {
                            is Message.User -> Message.User(message.text)
                            is Message.Assistant -> Message.Assistant(message.text, message.toolCalls)
                            else -> message
                        }
                    })
                }
                afterModel { state ->
                    if ((state.messages.lastOrNull() as? Message.Assistant)?.text == "bad") {
                        reask("fix")
                    }
                    state
                }
            }
        }
        agent.invoke("question")
        assertEquals(3, model.requests.size)
        return model.requests[2].messages.map { message ->
            when (message) {
                is Message.User -> "user:${message.text}"
                is Message.Assistant ->
                    if (message.toolCalls.isNotEmpty()) "assistant:${message.toolCalls.joinToString { it.name }}()"
                    else "assistant:${message.text}"
                is Message.ToolOutput -> "tool:${message.text}"
                else -> message.toString()
            }
        }
    }

    @Test
    fun `P2-01 rejected answer and its feedback stay before newer evidence when beforeModel copies messages`() = runTest {
        val untouched = thirdRequest(copyMessages = false)
        val copied = thirdRequest(copyMessages = true)

        val evidence = copied.indexOf("assistant:lookup()")
        assertTrue(evidence >= 0, "third request lost the tool call: $copied")
        for (earlier in listOf("assistant:bad", "user:fix")) {
            val at = copied.indexOf(earlier)
            assertTrue(at < 0 || at < evidence, "'$earlier' comes after the newer tool evidence: $copied")
        }
        assertEquals(untouched, copied, "a beforeModel that only copies messages changed what the model sees")
    }
}
