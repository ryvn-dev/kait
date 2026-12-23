@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class AdmittedTransfer(val requestId: String)

class SingleUseAdmissionTest {
    private val arguments = buildJsonObject { put("requestId", "r1") }

    @Test
    fun `an admitted call runs once and a second execute is refused without running the handler`() = runTest {
        val runs = mutableListOf<String>()
        val tool = ToolsBuilder<Unit>().apply {
            writeTool<AdmittedTransfer>(
                "transfer", "AdmittedTransfer",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> input.requestId },
            ) { _, _, key -> runs += key; "sent" }
        }.build().single()
        val admitted = assertIs<ToolAdmission.Admitted>(tool.admit(arguments, Unit))

        assertEquals("sent", admitted.execute("r1"))
        val again = assertFailsWith<KaitConfigurationException> { admitted.execute("r1") }

        assertEquals("KAIT-E134", again.code)
        assertEquals(listOf("r1"), runs)
        assertTrue(
            again.message!!.startsWith("KAIT-E134: The admission of tool 'transfer' was already executed, so the handler was not run again. "),
            again.message,
        )
    }

    @Test
    fun `a retry runs the allow check again and stops once it denies`() = runTest {
        var allowed = 0
        var attempts = 0
        val agent = createAgent<String> {
            model = FakeModel.ofSteps(FakeStep.toolCall("lookup", arguments), FakeStep.reply("done"))
            tools {
                readTool<AdmittedTransfer>(
                    "lookup", "Lookup",
                    allow = { _, _ ->
                        allowed++
                        if (allowed < 3) ToolDecision.Allow else ToolDecision.Deny("access revoked")
                    },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 5),
                ) { _, _ ->
                    attempts++
                    throw IllegalStateException("flaky")
                }
            }
        }

        val finished = agent.stream("x", context = "alice").toList().filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(3, allowed)
        assertEquals(2, attempts)
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue("access revoked" in finished.result, finished.result)
    }

    @Test
    fun `a retry runs restrictTools again and stops once a restriction denies`() = runTest {
        var restricted = 0
        var attempts = 0
        val agent = createAgent<String> {
            model = FakeModel.ofSteps(FakeStep.toolCall("lookup", arguments), FakeStep.reply("done"))
            restrictTools("office-hours") { _, _ ->
                restricted++
                if (restricted < 3) ToolDecision.Allow else ToolDecision.Deny("office closed")
            }
            tools {
                readTool<AdmittedTransfer>(
                    "lookup", "Lookup",
                    allow = { _, _ -> ToolDecision.Allow },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 5),
                ) { _, _ ->
                    attempts++
                    throw IllegalStateException("flaky")
                }
            }
        }

        val finished = agent.stream("x", context = "alice").toList().filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(3, restricted)
        assertEquals(2, attempts)
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)
        assertTrue("office closed" in finished.result, finished.result)
    }

    @Test
    fun `a retried write whose restriction then denies ends unknown, not rejected`() = runTest {
        var restricted = 0
        val keys = mutableListOf<String>()
        val agent = createAgent<String> {
            model = FakeModel.ofSteps(FakeStep.toolCall("transfer", arguments), FakeStep.reply("done"))
            restrictTools("office-hours") { _, _ ->
                restricted++
                if (restricted < 2) ToolDecision.Allow else ToolDecision.Deny("office closed")
            }
            tools {
                writeTool<AdmittedTransfer>(
                    "transfer", "Transfer",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "transfer:${input.requestId}" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 5),
                ) { _, _, key ->
                    keys += key
                    throw IllegalStateException("connection reset")
                }
            }
        }

        val finished = agent.stream("x", context = "alice").toList().filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(2, restricted)
        assertEquals(listOf("transfer:r1"), keys)
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
    }

    @Test
    fun `a retried write keeps its gate key on every attempt`() = runTest {
        val keys = mutableListOf<String>()
        var allowed = 0
        val agent = createAgent<String> {
            model = FakeModel.ofSteps(FakeStep.toolCall("transfer", arguments), FakeStep.reply("done"))
            tools {
                writeTool<AdmittedTransfer>(
                    "transfer", "AdmittedTransfer",
                    allow = { _, _ -> allowed++; ToolDecision.Allow },
                    idempotencyKey = { input, _ -> input.requestId },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3),
                ) { _, _, key ->
                    keys += key
                    if (keys.size < 3) throw ToolException("transfer", "not sent yet")
                    "sent"
                }
            }
        }

        assertEquals("done", agent.invoke("x", context = "alice").text)
        assertEquals(listOf("r1", "r1", "r1"), keys)
        assertEquals(3, allowed)
    }
}
