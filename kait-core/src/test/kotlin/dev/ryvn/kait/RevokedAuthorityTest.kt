package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
private data class RefundInput(val orderId: String)

private data class Staff(val principal: String, val canRefund: Boolean)

class RevokedAuthorityTest {

    private fun refund(orderId: String) =
        FakeStep.toolCall("refund", buildJsonObject { put("orderId", orderId) })

    @Test
    fun `the allow check runs at every call, so authority revoked between turns denies the next sensitive call`() = runTest {
        val refunds = CopyOnWriteArrayList<String>()
        val agent = createAgent<Staff> {
            model = FakeModel.ofSteps(
                refund("o-1"), FakeStep.reply("refunded"),
                refund("o-2"), FakeStep.reply("not refunded"),
            )
            retries = 0
            checkpointer = InMemoryCheckpointer()
            tools {
                writeTool<RefundInput>(
                    "refund",
                    "Refund an order",
                    allow = { _, staff ->
                        if (staff.canRefund) ToolDecision.Allow else ToolDecision.Deny("refund authority revoked")
                    },
                ) { input ->
                    refunds += input.orderId
                    "refunded"
                }
            }
        }

        agent.invoke("Refund o-1.", "c1", Staff("alice", canRefund = true))
        agent.invoke("Refund o-2.", "c1", Staff("alice", canRefund = false))

        assertEquals(listOf("o-1"), refunds.toList())
    }

    @Test
    @Ignore("No durable resume or execution authority exists yet that the tool gate re-validates on resume.")
    fun `a resumed run cannot reuse authority revoked while it was waiting`() = runTest {
        // Given a durable run for principal alice, started with refund authority,
        //   suspended (pending approval or durable step) before it calls refund,
        //   whose checkpoint stores an authority reference and never a raw bearer token.
        // When alice's refund authority is revoked, and the process restarts and resumes the run.
        // Then the resumed run re-validates authority before the refund call, refund never executes,
        //   the call is reported as rejected, and a child run started after resume cannot widen authority.
        val refunds = CopyOnWriteArrayList<String>()
        missingRuntime("durable resume with an execution authority the tool gate re-validates")
        assertEquals(emptyList(), refunds.toList())
    }
}
