package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CapabilityMiddlewareTest {

    private val order = buildJsonObject {
        put("storeId", "s1")
        put("requestId", "req-1")
    }

    private class Counters {
        val executions = AtomicInteger(0)
        val approvals = AtomicInteger(0)
        val guardrailChecks = AtomicInteger(0)
    }

    private fun guardedAgent(counters: Counters, throwOnError: Boolean = false): Agent<Caller> =
        createAgent<Caller> {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "purchase.create", arguments = order, id = "c1", usage = Usage(10, 5)),
                FakeStep.Reply("done", usage = Usage(20, 5)),
            )
            throwOnToolError = throwOnError
            tools {
                capability<CreateOrder>("purchase.create", "Create a purchase order") {
                    authorization { _, caller -> caller.canOrder }
                    idempotencyKey { input -> input.requestId }
                    execute { input ->
                        counters.executions.incrementAndGet()
                        "created ${input.requestId}"
                    }
                }
            }
            middleware {
                use(budgetMiddleware(maxTokens = 16))
                use(
                    inputGuardrailMiddleware("blocklist") { _ ->
                        counters.guardrailChecks.incrementAndGet()
                        GuardrailResult.Pass
                    },
                )
                use(
                    outputGuardrailMiddleware("blocklist") { _ ->
                        counters.guardrailChecks.incrementAndGet()
                        GuardrailResult.Pass
                    },
                )
                use(
                    approvalMiddleware { _ ->
                        counters.approvals.incrementAndGet()
                        ApprovalDecision.Allow
                    },
                )
            }
        }

    @Test
    fun `write capability denied by its own authorization under budget guardrail and approval middleware`() =
        runTest {
            val allowedCounters = Counters()
            val allowed = guardedAgent(allowedCounters).invoke("order", Caller(canOrder = true))
            assertEquals(1, allowedCounters.executions.get())

            val counters = Counters()
            val denied = guardedAgent(counters).invoke("order", Caller(canOrder = false))
            assertEquals(0, counters.executions.get())
            assertEquals(1, counters.approvals.get())
            assertEquals(allowedCounters.guardrailChecks.get(), counters.guardrailChecks.get())
            assertEquals("done", denied.text)
            val toolResult = denied.messages.filterIsInstance<Message.ToolResult>().single()
            assertEquals(true, toolResult.isError)
            assertTrue(toolResult.text.contains("KAIT-E109"))
            assertEquals(Usage(30, 10), allowed.usage)
            assertEquals(allowed.usage, denied.usage)
        }

    @Test
    fun `thrown authorization denial under middleware stays typed and executes nothing`() = runTest {
        val counters = Counters()
        val error = assertFailsWith<ToolAuthorizationException> {
            guardedAgent(counters, throwOnError = true).invoke("order", Caller(canOrder = false))
        }
        assertEquals("KAIT-E109", error.code)
        assertEquals(RunOutcome.AuthorizationDenied, error.outcome)
        assertEquals(0, counters.executions.get())
        assertEquals(1, counters.approvals.get())
    }
}
