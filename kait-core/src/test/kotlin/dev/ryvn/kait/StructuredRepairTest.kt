package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class RepairSentiment(val label: String, val score: Double)

@Serializable
data class RepairCity(val city: String)

@Serializable
private data class SchemaLabel(val label: String, val score: Double)

class StructuredRepairTest {
    @Test
    fun repairSucceedsAfterInvalidReplyWithToolsRunningOnce() = runTest {
        val toolRuns = AtomicInteger(0)
        val checkpointer = InMemoryCheckpointer()
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(
                name = "get_weather",
                arguments = buildJsonObject { put("city", "Taipei") },
            ),
            FakeStep.Reply("not json"),
            FakeStep.Reply("""{"label":"positive","score":0.9}"""),
        )
        val agent = createAgent {
            this.model = model
            this.checkpointer = checkpointer
            tools {
                readTool<RepairCity>("get_weather", "Weather") {
                    toolRuns.incrementAndGet()
                    "sunny"
                }
            }
        }
        val result = agent.invoke<RepairSentiment>("Classify Taipei weather", conversationId = "t1")
        assertEquals("positive", result.label)
        assertEquals(1, toolRuns.get())
        val history = checkpointer.load("t1")
        assertEquals(1, history.filterIsInstance<Message.User>().size)
        assertTrue(history.none { it is Message.Assistant && it.text == "not json" })
        assertTrue(history.none { it is Message.User && "could not be parsed" in it.text })
        assertEquals(
            """{"label":"positive","score":0.9}""",
            history.filterIsInstance<Message.Assistant>().last().text,
        )
        assertTrue(model.requests.last().tools.isEmpty())
    }

    @Test
    fun repairAttemptsAreBounded() = runTest {
        val model = FakeModel.scripted("bad", "still bad", "never reached")
        val agent = createAgent {
            this.model = model
            structuredRepairAttempts = 1
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<RepairSentiment>("Classify")
        }
        assertTrue("structuredRepairAttempts" in error.message!!)
        assertEquals(2, model.requests.size)
    }

    private fun filtered(message: Message.Assistant) = ModelResponse(message, finishReason = FinishReason.ContentFilter)

    @Test
    fun `a typed answer the content filter cut stops the run without a repair call`() = runTest {
        for (reply in listOf("", "{\"label\":\"pos", "{\"label\":\"positive\",\"score\":0.9}")) {
            val checkpointer = InMemoryCheckpointer()
            val model = FakeModel { filtered(Message.Assistant(reply)) }
            val agent = createAgent {
                this.model = model
                this.checkpointer = checkpointer
                structuredRepairAttempts = 3
            }
            val error = assertFailsWith<ModelRefusalException>(reply) {
                agent.invoke<RepairSentiment>("Classify", conversationId = "t1")
            }
            assertEquals("KAIT-E117", error.code)
            assertTrue("content filter" in error.message!!, error.message)
            assertEquals(1, model.requests.size, reply)
            assertEquals(emptyList(), checkpointer.load("t1"))
        }
    }

    @Test
    fun `a tool call in a reply the content filter cut does not run when a typed answer is expected`() = runTest {
        val toolRuns = AtomicInteger(0)
        val call = ToolCall("c1", "get_weather", buildJsonObject { put("city", "Taipei") })
        val agent = createAgent {
            model = FakeModel { filtered(Message.Assistant("", toolCalls = listOf(call))) }
            tools {
                readTool<RepairCity>("get_weather", "Weather") {
                    toolRuns.incrementAndGet()
                    "sunny"
                }
            }
        }
        assertFailsWith<ModelRefusalException> { agent.invoke<RepairSentiment>("Classify Taipei weather") }
        assertEquals(0, toolRuns.get())
    }

    @Test
    fun `a text answer the content filter cut is still returned with its finish reason`() = runTest {
        val agent = createAgent { model = FakeModel { filtered(Message.Assistant("The first half")) } }
        val result = agent.invoke("Tell me")
        assertEquals("The first half", result.text)
        assertEquals(FinishReason.ContentFilter, result.finishReason)
    }

    @Test
    fun lengthRepairsWithinAttempts() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.Reply("""{"label":"pos""", finishReason = FinishReason.Length),
            FakeStep.Reply("""{"label":"positive","score":0.9}"""),
        )
        val agent = createAgent { this.model = model }
        assertEquals(0.9, agent.invoke<RepairSentiment>("Classify").score)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun toolCallsDuringRepairDoNotExecute() = runTest {
        val toolRuns = AtomicInteger(0)
        val model = FakeModel.ofSteps(
            FakeStep.Reply("bad"),
            FakeStep.ToolCallStep(name = "get_weather", arguments = buildJsonObject { put("city", "Taipei") }),
            FakeStep.Reply("""{"label":"positive","score":0.9}"""),
        )
        val agent = createAgent {
            this.model = model
            structuredRepairAttempts = 2
            tools {
                readTool<RepairCity>("get_weather", "Weather") {
                    toolRuns.incrementAndGet()
                    "sunny"
                }
            }
        }
        val result = agent.invoke<RepairSentiment>("Classify")
        assertEquals("positive", result.label)
        assertEquals(0, toolRuns.get())
    }

    @Test
    fun aReplyWithSeveralJsonObjectsTakesARepairTurn() = runTest {
        val model = FakeModel.scripted(
            """For example {"label":"negative","score":0.1} would be wrong. Answer: {"label":"positive","score":0.9}""",
            """{"label":"positive","score":0.9}""",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        assertEquals(0.9, agent.invoke<RepairSentiment>("Classify").score)
        assertEquals(2, model.requests.size)
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("several JSON objects" in repair, repair)
    }

    @Test
    fun unknownKeyIsASchemaFailure() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted(
                """{"label":"positive","score":0.9,"confidence":"high"}""",
            )
            maxRetries = 0
            structuredRepairAttempts = 0
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<SchemaLabel>("Classify")
        }
        assertEquals(StructuredOutputFailure.Schema, error.causeKind, error.message)
        assertEquals("confidence", error.field)
    }

    @Test
    fun unknownKeyRepairMessageNamesTheKeyWithoutCallingItInvalidJson() = runTest {
        val model = FakeModel.scripted(
            """{"label":"positive","score":0.9,"confidence":"high"}""",
            """{"label":"positive","score":0.9}""",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
        }
        agent.invoke<SchemaLabel>("Classify")
        val repair = model.requests[1].messages.filterIsInstance<Message.User>().last().text
        assertTrue("confidence" in repair, repair)
        assertFalse("not valid JSON" in repair, repair)
        assertFalse("ignoreUnknownKeys" in repair, repair)
        assertFalse("Json {}" in repair, repair)
    }

    @Test
    fun wrongTypeIsASchemaFailure() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("""{"label":"positive","score":"high"}""")
            maxRetries = 0
            structuredRepairAttempts = 0
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<SchemaLabel>("Classify")
        }
        assertEquals(StructuredOutputFailure.Schema, error.causeKind, error.message)
    }

    @Test
    fun trailingProseWithABraceGroupIsNotSeveralObjects() = runTest {
        val model = FakeModel.scripted(
            "{\"label\":\"positive\",\"score\":0.9}\n" +
                "The reply follows the {label, score} shape.",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            structuredRepairAttempts = 0
        }
        assertEquals(0.9, agent.invoke<SchemaLabel>("Classify").score)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun trailingProseWithAnUnbalancedBraceIsNotSeveralObjects() = runTest {
        val model = FakeModel.scripted(
            "{\"label\":\"positive\",\"score\":0.9}\nSee the {label field.",
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 0
            structuredRepairAttempts = 0
        }
        assertEquals(0.9, agent.invoke<SchemaLabel>("Classify").score)
        assertEquals(1, model.requests.size)
    }
}
