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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class CharacterizationInput(val value: String)

private class Desk(val name: String)

class CurrentBehaviourCharacterizationTest {

    @Test
    fun `tool name with a dot fails registration before any model call`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.reply("done"))
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                this.model = model
                tools {
                    readTool<CharacterizationInput>("booking.create", "Create") { "created ${it.value}" }
                }
            }
        }
        assertEquals("KAIT-E213", error.code)
        assertEquals(0, model.requests.size)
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
            maxRetries = 0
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
            maxRetries = 0
            timeout = 100.milliseconds
        }
        assertFailsWith<KaitTimeoutException> { agent.invoke("first") }
        assertFailsWith<KaitTimeoutException> { agent.invoke("second") }
        slow = false
        assertEquals("ok", agent.invoke("third").text)
    }

    @Test
    @OptIn(ExperimentalKaitApi::class)
    fun `current behaviour - a tool built for another context type registers and fails only when called`() = runTest {
        var bookings = 0
        val deskTools = ToolsBuilder<Desk>().apply {
            readTool<CharacterizationInput>("whoami", "Who am I") { _, desk -> desk.name }
            writeTool<CharacterizationInput>("book_desk", "Book a desk", allow = { _, desk -> ToolDecision.Allow.also { desk.name } }) {
                bookings++
                "booked"
            }
        }.build()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("whoami", buildJsonObject { put("value", "x") }),
            FakeStep.toolCall("book_desk", buildJsonObject { put("value", "x") }),
            FakeStep.reply("done"),
        )
        val agent = createAgent<String> {
            this.model = model
            tools { addAll(deskTools) }
        }
        assertEquals("done", agent.invoke("go", context = "tenant-1").text)
        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        val read = outputs.first()
        assertTrue(read.isError && "cannot be cast" in read.text, read.text)
        val write = outputs.last()
        assertTrue(write.isError && "allow check failed" in write.text, write.text)
        assertEquals(0, bookings)
    }
}
