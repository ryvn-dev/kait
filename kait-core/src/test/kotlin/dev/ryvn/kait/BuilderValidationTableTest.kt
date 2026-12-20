@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private class BuilderProbeInput(val id: String)

class BuilderValidationTableTest {

    private fun assertInvalid(label: String, named: String, block: AgentBuilder<Unit>.() -> Unit) {
        val error = assertFailsWith<KaitConfigurationException>(label) {
            createAgent {
                model = FakeModel.scripted("x")
                block()
            }
        }
        assertEquals("KAIT-E216", error.code, label)
        assertEquals(RunOutcome.ConfigurationError, error.outcome, label)
        assertTrue(named in error.message!!, "$label: ${error.message}")
    }

    @Test
    fun `every invalid builder setting fails the build with KAIT-E216 naming the setting`() {
        val cases = listOf<Pair<String, AgentBuilder<Unit>.() -> Unit>>(
            "maxSteps" to { maxSteps = 0 },
            "maxSteps" to { maxSteps = -1 },
            "maxParallelTools" to { maxParallelTools = 0 },
            "maxParallelTools" to { maxParallelTools = -5 },
            "maxRetries" to { maxRetries = -1 },
            "maxProviderAttempts" to { maxProviderAttempts = 0 },
            "maxProviderAttempts" to { maxProviderAttempts = -1 },
            "structuredRepairAttempts" to { structuredRepairAttempts = -1 },
            "maxReasks" to { maxReasks = -1 },
            "timeout" to { timeout = 0.seconds },
            "timeout" to { timeout = (-1).seconds },
            "modelCallTimeout" to { modelCallTimeout = 0.seconds },
            "modelCallTimeout" to { modelCallTimeout = (-1).seconds },
            "cleanupTimeout" to { cleanupTimeout = 0.seconds },
            "cleanupTimeout" to { cleanupTimeout = (-1).seconds },
        )
        for ((named, block) in cases) assertInvalid(named, named, block)

        val noModel = assertFailsWith<KaitConfigurationException> { createAgent { } }
        assertEquals("KAIT-E216", noModel.code)
        assertTrue("model = ..." in noModel.message!!, noModel.message)
        assertTrue("was not built" in noModel.message!!, noModel.message)
    }

    @Test
    fun `duplicate tools and blank or repeated restrictions fail with KAIT-E216`() {
        assertInvalid("duplicate builder tools", "lookup") {
            tools {
                readTool<BuilderProbeInput>("lookup", "Look up") { _, _ -> "one" }
                readTool<BuilderProbeInput>("lookup", "Look up again") { _, _ -> "two" }
            }
        }
        assertInvalid("blank restriction", "restriction name") {
            restrictTools("") { _, _ -> ToolDecision.Allow }
        }
        assertInvalid("blank restriction spaces", "restriction name") {
            restrictTools("   ") { _, _ -> ToolDecision.Allow }
        }
        assertInvalid("repeated restriction", "unique name") {
            restrictTools("tenant") { _, _ -> ToolDecision.Allow }
            restrictTools("tenant") { _, _ -> ToolDecision.Allow }
        }
    }

    @Test
    fun `boundary builder settings build and run`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("ok", "still ok")
            maxSteps = 1
            maxParallelTools = 1
            maxRetries = 0
            maxProviderAttempts = 1
            structuredRepairAttempts = 0
            maxReasks = 0
            timeout = null
            modelCallTimeout = null
            cleanupTimeout = null
        }
        assertEquals("ok", agent.invoke("hi").text)

        val timed = createAgent {
            model = FakeModel.scripted("timed ok")
            timeout = 10.seconds
            modelCallTimeout = 5.seconds
            cleanupTimeout = 1.milliseconds
        }
        assertEquals("timed ok", timed.invoke("hi").text)
    }
}
