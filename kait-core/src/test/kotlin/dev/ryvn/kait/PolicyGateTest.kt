package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PolicyGateTest {
    @Test
    fun `deny overrides await approval and allow`() {
        val decision = PolicyEvaluator.evaluate(
            listOf(
                PolicyDecision.Allow,
                PolicyDecision.AwaitApproval("wait"),
                PolicyDecision.Deny("no"),
            ),
        )
        assertEquals(PolicyDecision.Deny("no"), decision)
    }

    @Test
    fun `global policy denial blocks execute and middleware cannot bypass gate`() = runTest {
        var executed = 0
        var middlewareSawTool = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            policy("global-deny") { _, _ -> PolicyDecision.Deny("maintenance window") }
            tools {
                tool<AlphaInput>("work", "Work") {
                    executed++
                    "ok"
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    middlewareSawTool++
                    handler(request)
                }
            }
        }
        val events = agent.stream("go").toList()
        assertEquals(0, executed)
        assertEquals(0, middlewareSawTool)
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(1, finished.size)
        assertEquals(ToolCallOutcome.Rejected, finished.single().outcome)
    }

    @Test
    fun `awaiting approval is distinct from policy rejected`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            throwOnToolError = true
            policy("needs-approval") { _, _ ->
                PolicyDecision.AwaitApproval("manager sign-off")
            }
            tools {
                tool<AlphaInput>("work", "Work") { "ok" }
            }
        }
        val error = assertFailsWith<AwaitingApprovalException> { agent.invoke("go") }
        assertEquals("KAIT-E116", error.code)
        assertEquals(RunOutcome.AwaitingApproval, error.outcome)
    }

    @Test
    fun `capability authorization denial outcome is policy rejected`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall(
                    "purchase.create",
                    buildJsonObject {
                        put("storeId", "s1")
                        put("requestId", "r1")
                    },
                ),
                FakeStep.reply("done"),
            )
            throwOnToolError = true
            tools {
                capability<CreateOrder>("purchase.create", "Create") {
                    authorization { _, _ -> false }
                    idempotencyKey { it.requestId }
                    execute { "created" }
                }
            }
        }
        val error = assertFailsWith<ToolAuthorizationException> { agent.invoke("go") }
        assertEquals(RunOutcome.PolicyRejected, error.outcome)
    }

    @Test
    fun `manifest lists declared policies`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            policy("global-deny") { _, _ -> PolicyDecision.Allow }
        }
        assertTrue(agent.manifestJson().contains("global-deny"))
    }
}
