@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

@Serializable
private data class AuditPublishInput(val post: String)

class Alpha1AuditOperationIdentityTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val keys = CopyOnWriteArrayList<String>()

    private val agent = createAgent<Traveller> {
        model = FakeModel.scripted("unused")
        clock = this@Alpha1AuditOperationIdentityTest.clock
        maxRetries = 0
        tools {
            writeTool<AuditPublishInput>(
                "publish", "Publish a post",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { input, _, key ->
                keys += key
                "published ${input.post}"
            }
        }
    }

    private val alice = Traveller("alice", "bearer-1")
    private val publish = buildJsonObject { put("post", "p1") }

    private suspend fun approvedCall(runId: String, stepId: String): ApprovalCall {
        val call: suspend KaitRunScope<Traveller>.() -> ApprovalCall = {
            callAfterApproval(stepId, 1, "publish", publish, "alice", "acme", "d1", at("12:00"))
        }
        val waiting = assertIs<ApprovalCall.Waiting>(agent.runScope(store, runId, alice, block = call))
        store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "admin")
        return agent.runScope(store, runId, alice, block = call)
    }

    @Test
    fun `P1-01 two distinct approval steps never share an idempotency key`() = runTest {
        assertIs<ApprovalCall.Done>(approvedCall(runId = "a:b", stepId = "c"))
        assertIs<ApprovalCall.Done>(approvedCall(runId = "a", stepId = "b:c"))

        assertEquals(2, keys.size)
        assertNotEquals(keys[0], keys[1], "run 'a:b' step 'c' and run 'a' step 'b:c' got one key: $keys")
    }

    @Test
    fun `P1-01 two distinct durable step writes never share an idempotency key`() = runTest {
        val call = ToolCall("call_1", "publish", publish)
        agent.runScope(store, "x:y", alice) {
            durableStep("z", 1, boundTo = "z") { tools.call(call, 1, 0).text }
        }
        agent.runScope(store, "x", alice) {
            durableStep("y:z", 1, boundTo = "y:z") { tools.call(call, 1, 0).text }
        }

        assertEquals(2, keys.size)
        assertNotEquals(keys[0], keys[1], "run 'x:y' step 'z' and run 'x' step 'y:z' got one key: $keys")
    }
}
