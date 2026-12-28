@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.manifest
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class MiddlewareManifestTest {
    @Test
    fun `the manifest takes the middleware of this module for Kait's own, which leaves no question open`() {
        val fake = FakeModel.scripted("x")
        val agent = createAgent {
            model = fake
            maxRetries = 0
            tools { readTool<CityInput>("find", "Finds") { "none" } }
            middleware {
                use(listenerMiddleware(object : AgentListener<Unit> {}))
                use(summarizationMiddleware(fake, triggerTokens = 1000))
                use(toolTimeoutMiddleware(5.seconds))
                use(inputGuardrailMiddleware("in") { GuardrailResult.Pass })
                use(outputGuardrailMiddleware("out") { GuardrailResult.Pass })
                use(toolOutputLimitMiddleware(1000))
                use(toolSearchMiddleware { readTool<CityInput>("weather", "Weather in a city") { "rain" } })
                use(oldToolResultsMiddleware(3) { readTool<CityInput>("history", "Weather of a past year") { "rain" } })
            }
        }
        val manifest = agent.manifest()
        assertEquals(List(8) { "kait" }, manifest.getValue("middleware").jsonArray.map { it.jsonObject.getValue("origin").jsonPrimitive.content })
        assertEquals(
            listOf("outside-the-agent"),
            manifest.getValue("notEstablished").jsonArray.map { it.jsonObject.getValue("id").jsonPrimitive.content },
        )
    }
}
