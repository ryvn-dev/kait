package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.operationIdFor
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@Serializable
private data class ChargeInput(val amount: Int)

class OperationIdentityTest {

    @Test
    fun `operation id survives a replayed step`() = runTest {
        val seen = mutableListOf<String>()
        val keys = mutableListOf<String>()
        fun agent(modelCallId: String) = createAgent {
            model = FakeModel(
                listOf(
                    FakeStep.ToolCallStep(
                        name = "charge",
                        arguments = buildJsonObject { put("amount", 10) },
                        id = modelCallId,
                    ),
                    FakeStep.reply("done"),
                ),
            )
            maxRetries = 0
            tools {
                writeTool<ChargeInput>(
                    "charge", "Charge",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, key -> keys += key; "charged" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    seen += request.operationId
                    handler(request)
                }
            }
        }

        val first = agent("model-call-a").invoke("charge")
        val replay = agent("model-call-b").invoke("charge")

        assertEquals("${first.runId}:0:0", seen[0])
        assertEquals("${replay.runId}:0:0", seen[1])
        assertEquals(seen, keys)
        assertEquals(
            operationIdFor(first.runId, 0, 0),
            operationIdFor(first.runId, 0, 0),
        )
        assertTrue(seen.none { it.contains("model-call") })
    }

    @Test
    fun `a write without an idempotency key is not retried and doubt is unknown`() = runTest {
        val executions = AtomicInteger()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("charge", buildJsonObject { put("amount", 10) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<ChargeInput>(
                    "charge", "Charge",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = RepeatIsNewWrite,
                ) { _, _, _ ->
                    executions.incrementAndGet()
                    throw IOException("response lost after commit")
                }
            }
        }

        val events = agent.stream("charge").toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(1, executions.get())
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertTrue(finished.result.contains("outcome is unknown"))
        assertTrue(finished.result.contains(":0:0"))
    }
}
