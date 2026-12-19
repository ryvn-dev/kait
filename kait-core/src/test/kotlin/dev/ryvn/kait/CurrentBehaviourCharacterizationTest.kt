package dev.ryvn.kait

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
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class CharacterizationInput(val value: String)

class CurrentBehaviourCharacterizationTest {

    @Test
    fun `tool name with a dot is accepted at registration and callable`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "booking.create",
                    buildJsonObject { put("value", "x") },
                ),
                FakeStep.reply("done"),
            )
            retries = 0
            tools {
                readTool<CharacterizationInput>("booking.create", "Create") { "created ${it.value}" }
            }
        }
        assertEquals("done", agent.invoke("go").text)
    }

    @Test
    fun `write tool without an idempotency key runs twice on a repeated call`() = runTest {
        var executions = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("charge", buildJsonObject { put("value", "x") }),
                FakeStep.toolCall("charge", buildJsonObject { put("value", "x") }),
                FakeStep.reply("done"),
            )
            retries = 0
            tools {
                writeTool<CharacterizationInput>(
                    "charge",
                    "Charge",
                    allow = { _, _ -> ToolDecision.Allow },
                ) {
                    executions++
                    "charged"
                }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(2, executions)
    }

    @Test
    fun `run timeout bounds each invoke separately`() = runTest {
        var slow = true
        val model = FakeModel { _ ->
            if (slow) delay(5_000)
            ModelResponse(Message.Assistant("ok"), Usage(1, 1), FinishReason.Stop)
        }
        val agent = createAgent {
            this.model = model
            retries = 0
            timeout = 100.milliseconds
        }
        assertFailsWith<KaitTimeoutException> { agent.invoke("first") }
        assertFailsWith<KaitTimeoutException> { agent.invoke("second") }
        slow = false
        assertEquals("ok", agent.invoke("third").text)
    }
}
