package dev.ryvn.kait.middleware

import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A `perTool` name that is no tool of the agent leaves its tool on the default timeout, so the middleware says so. */
class ToolTimeoutMiddlewareNamesTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun agent(perTool: Map<String, Duration>, vararg calls: String): SimpleAgent = createAgent {
        val steps = calls.map { FakeStep.toolCall(it, buildJsonObject { put("city", "A") }) } + FakeStep.reply("done")
        model = FakeModel.ofSteps(*steps.toTypedArray())
        tools {
            readTool<CityInput>("lookup", "Lookup") { input -> input.city }
            readTool<CityInput>("report", "Report") { input -> input.city }
        }
        middleware { use(toolTimeoutMiddleware(1.seconds, perTool = perTool)) }
    }

    private fun lines() = CapturedLogs.from("dev.ryvn.kait.middleware.ToolTimeoutMiddleware")

    @Test
    fun `a name that matches no tool is logged once at WARN with the timeout used instead`() = runTest {
        agent(mapOf("look_up" to 5.seconds), "lookup", "report").invoke("go")

        val line = lines().single()
        assertEquals(Level.WARN, line.level)
        for (part in listOf("'look_up'", "'lookup'", "1s")) assertTrue(part in line.message, line.message)
    }

    @Test
    fun `a misspelt name among good ones is the only one named`() = runTest {
        agent(mapOf("lookup" to 5.seconds, "reports" to 5.seconds), "lookup", "report").invoke("go")

        val line = lines().single()
        assertTrue("'reports'" in line.message && "'lookup'" !in line.message, line.message)
    }

    @Test
    fun `names that are all tools of the agent log nothing, whichever tool is called first`() = runTest {
        agent(mapOf("report" to 5.seconds), "lookup", "report").invoke("go")

        assertEquals(emptyList(), lines())
    }
}
