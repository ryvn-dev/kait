package dev.ryvn.kait.middleware

import dev.ryvn.kait.Agent
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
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
        val restrictions = AtomicInteger(0)
        val guardrailChecks = AtomicInteger(0)
    }

    private fun guardedAgent(counters: Counters, throwOnError: Boolean = false): Agent<Caller> =
        createAgent<Caller> {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "purchase_create", arguments = order, id = "c1", usage = Usage(10, 5)),
                FakeStep.Reply("done", usage = Usage(20, 5)),
            )
            throwOnToolError = throwOnError
            restrictTools("audit") { _, _ ->
                counters.restrictions.incrementAndGet()
                ToolDecision.Allow
            }
            tools {
                writeTool<CreateOrder>("purchase_create", "Create a purchase order", allow = { input, context -> if ((context.canOrder)) ToolDecision.Allow else ToolDecision.Deny("not allowed for this caller") }, idempotencyKey = { input, _ -> input.requestId }) { input, _, _ -> counters.executions.incrementAndGet()
                        "created ${input.requestId}" }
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
            }
        }

    @Test
    fun `write tool denied by its own allow check under budget guardrail and a restriction`() =
        runTest {
            val allowedCounters = Counters()
            val allowed = guardedAgent(allowedCounters).invoke("order", context = Caller(canOrder = true))
            assertEquals(1, allowedCounters.executions.get())

            val counters = Counters()
            val denied = guardedAgent(counters).invoke("order", context = Caller(canOrder = false))
            assertEquals(0, counters.executions.get())
            assertEquals(0, counters.restrictions.get())
            assertEquals(allowedCounters.guardrailChecks.get(), counters.guardrailChecks.get())
            assertEquals("done", denied.text)
            val toolResult = denied.messages.filterIsInstance<Message.ToolOutput>().single()
            assertEquals(true, toolResult.isError)
            assertTrue(toolResult.text.contains("tool call denied"))
            assertEquals(Usage(30, 10), allowed.usage)
            assertEquals(allowed.usage, denied.usage)
        }

    @Test
    fun `allow denial thrown under middleware stays typed and executes nothing`() = runTest {
        val counters = Counters()
        val error = assertFailsWith<ToolDeniedException> {
            guardedAgent(counters, throwOnError = true).invoke("order", context = Caller(canOrder = false))
        }
        assertEquals("KAIT-E114", error.code)
        assertEquals(RunOutcome.Rejected, error.outcome)
        assertEquals(0, counters.executions.get())
        assertEquals(0, counters.restrictions.get())
    }
}
