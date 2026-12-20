package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class ReportingInput(val value: String = "x")

@Serializable
data class ReportingOutput(val label: String)

class FailureReportingTest {
    private fun toolAgent(
        throwOnError: Boolean = false,
        handler: suspend (ReportingInput) -> String,
    ): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
            FakeStep.reply("done"),
        )
        throwOnToolError = throwOnError
        tools {
            readTool<ReportingInput>("work", "Work") { input -> handler(input) }
        }
    }

    @Test
    fun `thrown tool error still emits exactly one terminal event`() = runTest {
        val agent = toolAgent(throwOnError = true) { throw IllegalStateException("boom") }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<ToolException> { agent.stream("go").toList(events) }
        val started = events.filterIsInstance<AgentEvent.ToolStarted>()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(1, started.size)
        assertEquals(1, finished.size)
        assertEquals(started.single().id, finished.single().id)
        assertEquals(ToolCallOutcome.Failed, finished.single().outcome)
        assertTrue(finished.single().isError)
    }

    @Test
    fun `denied write tool emits rejected terminal event and does not execute`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase_create",
                    buildJsonObject {
                        put("storeId", "s1")
                        put("requestId", "r1")
                    },
                ),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<CreateOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { _, _, _ -> executed++
                        "created" }
            }
        }
        val events = agent.stream("go").toList()
        assertEquals(0, executed)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(1, finished.size)
        assertEquals(ToolCallOutcome.Rejected, finished.single().outcome)
    }

    @Test
    fun `denied write tool with throwOnToolError emits rejected terminal before throwing`() =
        runTest {
            val agent = createAgent {
                model = FakeModel.ofSteps(
                    FakeStep.toolCall(
                        "purchase_create",
                        buildJsonObject {
                            put("storeId", "s1")
                            put("requestId", "r1")
                        },
                    ),
                    FakeStep.reply("done"),
                )
                throwOnToolError = true
                tools {
                    writeTool<CreateOrder>("purchase_create", "Create", allow = { _, _ -> ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { _, _, _ -> "created" }
                }
            }
            val events = mutableListOf<AgentEvent>()
            val error = assertFailsWith<ToolDeniedException> {
                agent.stream("go").toList(events)
            }
            assertEquals("KAIT-E114", error.code)
            val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
            assertEquals(1, finished.size)
            assertEquals(ToolCallOutcome.Rejected, finished.single().outcome)
        }

    @Test
    fun `cancelled tool emits cancelled terminal event`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            timeout = kotlin.time.Duration.parse("50ms")
            tools {
                readTool<ReportingInput>("work", "Work") {
                    entered.complete(Unit)
                    delay(60_000)
                    "late"
                }
            }
        }
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<KaitTimeoutException> { agent.stream("go").toList(events) }
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(1, finished.size)
        assertEquals(ToolCallOutcome.Cancelled, finished.single().outcome)
    }

    @Test
    fun `consumer stopping collection cancels the running tool`() = runTest {
        val entered = CompletableDeferred<Unit>()
        var toolCancelled = false
        val agent = toolAgent {
            entered.complete(Unit)
            try {
                delay(60_000)
            } catch (e: kotlinx.coroutines.CancellationException) {
                toolCancelled = true
                throw e
            }
            "late"
        }
        val job = launch {
            agent.stream("go").collect { }
        }
        entered.await()
        job.cancel()
        job.join()
        assertTrue(toolCancelled)
    }

    @Test
    fun `non-object root structured output fails with coded diagnostic not NPE`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("[1,2]")
        }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.invoke<List<Int>>("list")
        }
        assertEquals("KAIT-E207", error.code)
    }

    @Test
    fun `non-object root tool input fails registration with coded diagnostic`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("x")
                tools {
                    readTool<String>("echo", "Echo") { it }
                }
            }
        }
        assertEquals("KAIT-E207", error.code)
    }

    @Test
    fun `structured output failure keeps raw reply off the message`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.reply("SECRET-RAW-REPLY"),
                FakeStep.reply("SECRET-RAW-REPLY"),
            )
            structuredRepairAttempts = 1
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<ReportingOutput>("classify")
        }
        assertEquals("KAIT-E105", error.code)
        assertEquals(StructuredOutputFailure.RepairsExhausted, error.kind)
        assertTrue(!error.message!!.contains("SECRET-RAW-REPLY"))
        assertEquals("SECRET-RAW-REPLY", error.rawReply)
        assertTrue(!error.message!!.contains("Reply with only"))
    }

    @Test
    fun `structured domain validation failure kind is domain`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.reply("""{"label":"bad"}"""),
                FakeStep.reply("""{"label":"bad"}"""),
            )
            structuredRepairAttempts = 1
        }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<ReportingOutput>("classify") { value ->
                if (value.label == "bad") "label not allowed" else null
            }
        }
        assertEquals(StructuredOutputFailure.Domain, error.causeKind)
    }

    @Test
    fun `checkpoint save failure after tool ran reads as uncertain`() = runTest {
        var executed = 0
        val failing = object : Checkpointer {
            override val versioning = CheckpointVersioning.LastWriterWins
            override suspend fun load(conversationId: String): List<Message> = emptyList()
            override suspend fun save(conversationId: String, messages: List<Message>) {
                throw IllegalStateException("disk full")
            }
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            checkpointer = failing
            tools {
                readTool<ReportingInput>("work", "Work") {
                    executed++
                    "ok"
                }
            }
        }
        val error = assertFailsWith<CheckpointException> { agent.invoke("go", "t1") }
        assertEquals(1, executed)
        assertTrue(error.uncertain)
        assertTrue(error.message!!.contains("uncertain", ignoreCase = true))
        assertTrue(error.message!!.contains("not safe to rerun", ignoreCase = true))
    }

    @Test
    fun `slow consumer keeps order and cancellation stops producer`() = runTest {
        val chunks = (1..200).map { "c$it " }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.Reply(chunks.joinToString(""), chunks = chunks),
            )
        }
        val seen = mutableListOf<String>()
        val job = async {
            agent.stream("go").collect { event ->
                if (event is AgentEvent.Token) {
                    seen += event.text
                    delay(1)
                }
            }
        }
        delay(20)
        val producedBeforeCancel = seen.size
        assertTrue(producedBeforeCancel in 1 until 200)
        job.cancel()
        runCatching { job.await() }
        assertEquals(chunks.take(seen.size), seen)
    }
}
