@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.boundToHash
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@Serializable
private data class EarlierPublishInput(val post: String)

/** Records shaped as 0.1.0-alpha.1 wrote them, for run and step ids whose keys the escaped encoding writes differently. */
class OperationIdCompatibilityTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val keys = CopyOnWriteArrayList<String>()
    private val alice = Traveller("alice", "bearer-1")
    private val publish = buildJsonObject { put("post", "p1") }

    private val agent = createAgent<Traveller> {
        model = FakeModel.scripted("unused")
        clock = this@OperationIdCompatibilityTest.clock
        tools {
            writeTool<EarlierPublishInput>(
                "publish", "Publish a post",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { input, _, key ->
                keys += key
                "published ${input.post}"
            }
        }
    }

    private suspend fun startedApproval(runId: String, step: StepKey, earlierKey: String): Long {
        val created = store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        val intent = buildJsonObject {
            put("v", 1)
            put("tool", "publish")
            put("argumentsHash", canonicalArgumentsHash(publish))
            put("approvalId", "approval-1")
            put("idempotencyKey", earlierKey)
        }
        return store.startStep(runId, step, intent, created)
    }

    private suspend fun approvalCall(runId: String, stepId: String): ApprovalCall =
        agent.runScope(store, runId, alice) {
            callAfterApproval(stepId, 1, "publish", publish, "alice", "acme", "d1", at("12:00"))
        }

    private suspend fun recordedKey(runId: String, step: StepKey): String =
        store.loadRun(runId)!!.stepRecord(step)!!.intent!!.jsonObject.getValue("idempotencyKey").jsonPrimitive.content

    @Test
    fun `an approval call completed under the earlier encoding is replayed and keeps its recorded key`() = runTest {
        val step = StepKey("c", 1)
        val started = startedApproval("a:b", step, earlierKey = "a:b:c@1")
        store.completeStep(
            "a:b", step,
            buildJsonObject {
                put("v", 1)
                put("outcome", "completed")
                put("text", "published p1")
            },
            started,
        )

        val done = assertIs<ApprovalCall.Done>(approvalCall("a:b", "c"))

        assertEquals("published p1", done.result.text)
        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals("a%3Ab:c@1", done.result.toolCallId)
        assertEquals("a:b:c@1", recordedKey("a:b", step))
        assertEquals(emptyList(), keys)
    }

    @Test
    fun `an approval call left started under the earlier encoding stays unknown and never runs`() = runTest {
        val step = StepKey("b:c", 1)
        startedApproval("a", step, earlierKey = "a:b:c@1")

        val unknown = assertFailsWith<ExecutionConflictException> { approvalCall("a", "b:c") }

        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        assertEquals("a:b:c@1", recordedKey("a", step))
        assertEquals(emptyList(), keys)
    }

    @Test
    fun `a durable step completed under the earlier encoding returns its result without running`() = runTest {
        val step = StepKey("y:z", 1)
        val created = store.saveRun("x", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        val intent = buildJsonObject {
            put("step", step.id)
            put("version", step.version)
            put("boundTo", boundToHash(JsonPrimitive("y:z")))
        }
        val started = store.startStep("x", step, intent, created)
        store.completeStep("x", step, buildJsonObject { put("v", 1); put("result", "published p1") }, started)

        val result = agent.runScope(store, "x", alice) {
            durableStep("y:z", 1, boundTo = "y:z") { tools.call(ToolCall("call_1", "publish", publish), 1, 0).text }
        }

        assertEquals("published p1", result)
        assertEquals(emptyList(), keys)
    }
}
