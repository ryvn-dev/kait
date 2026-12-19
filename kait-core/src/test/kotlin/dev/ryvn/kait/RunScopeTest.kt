@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class ScopeInput(val id: String)

class RunScopeTest {
    @Test fun `managed model and tool share gate and usage`() = runTest {
        var executions = 0
        val agent = createAgent {
            model = FakeModel.scripted("plan")
            tools {
                writeTool<ScopeInput>(
                    "write", "write",
                    allow = { _, _ -> ToolDecision.Deny("no") },
                ) {
                    executions++
                    "done"
                }
            }
        }
        agent.runScope {
            assertEquals("plan", model.complete("plan").message.text)
            assertTrue(usage().totalTokens > 0)
            val denied = tools.call("write", buildJsonObject { put("id", "1") })
            assertEquals(ToolCallOutcome.Rejected, denied.outcome)
        }
        assertEquals(0, executions)
    }

    @Test fun `child scope has new id and shared usage`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        agent.runScope {
            val parent = runId
            model.complete("x")
            child {
                assertNotEquals(parent, runId)
                assertTrue(usage().totalTokens > 0)
            }
        }
    }

    @Test fun `deadline bounds scope work`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        assertFailsWith<KaitTimeoutException> {
            agent.runScope {
                withDeadline(10.milliseconds) { delay(1_000) }
            }
        }
    }
}
