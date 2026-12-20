@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.KaitRuntime
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertSame

@Serializable
private data class RuntimeLookup(val id: String)

class AgentRuntimeTest {
    private class RecordingRuntime : AgentRuntime {
        var spec: AgentSpec<*>? = null
        override val name: String = "recording"
        override fun <C> agent(spec: AgentSpec<C>): Agent<C> {
            this.spec = spec
            return KaitRuntime.agent(spec)
        }
    }

    private fun middlewareNames(manifest: kotlinx.serialization.json.JsonObject): List<String> =
        manifest.getValue("middleware").jsonArray.map {
            it.jsonObject.getValue("name").jsonPrimitive.content
        }

    @Test
    fun `runtime receives the builder settings and only the user middleware`() = runTest {
        val runtime = RecordingRuntime()
        val model = FakeModel.scripted("hello")
        val agent = createAgent(runtime) {
            this.model = model
            maxRetries = 2
            maxSteps = 5
            tools { readTool<RuntimeLookup>("lookup", "Lookup") { "found ${it.id}" } }
            restrictTools("office-hours") { _, _ -> ToolDecision.Allow }
        }
        val spec = assertNotNull(runtime.spec)
        assertSame(model, spec.model)
        assertEquals(2, spec.maxRetries)
        assertEquals(5, spec.maxSteps)
        assertEquals(listOf("lookup"), spec.tools.map { it.name })
        assertEquals(listOf("office-hours"), spec.restrictions.map { it.name })
        assertEquals(emptyList(), spec.middleware)
        assertEquals(emptyList(), middlewareNames(spec.manifest()))
        assertEquals(listOf("RetryMiddleware"), middlewareNames(agent.manifest()))
        assertEquals("hello", agent.invoke("hi").text)
    }

    @Test
    fun `runtime receives the static and computed system prompts and each restriction`() = runTest {
        val runtime = RecordingRuntime()
        val sent = mutableListOf<List<Message>>()
        val agent = createAgent(runtime) {
            model = FakeModel { request ->
                sent += request.messages
                ModelResponse(Message.Assistant("ok"), Usage(1, 1))
            }
            systemPrompt = "Static."
            systemPrompt { _, state -> "Computed at step ${state.step}." }
            restrictTools("office-hours") { _, _ -> ToolDecision.Allow }
        }
        val spec = assertNotNull(runtime.spec)
        assertEquals("Static.", spec.systemPrompt)
        assertNotNull(spec.dynamicSystemPrompt)
        val restriction: ToolRestriction<*> = spec.restrictions.single()
        assertEquals("office-hours", restriction.name)
        agent.invoke("hi")
        assertEquals(
            listOf(Message.System("Static."), Message.System("Computed at step 0.")),
            sent.single().filterIsInstance<Message.System>(),
        )
    }

    @Test
    fun `the default createAgent runs on the built-in runtime`() {
        val default = createAgent { model = FakeModel.scripted("x") }
        val explicit = createAgent(KaitRuntime) { model = FakeModel.scripted("x") }
        assertEquals("kait", KaitRuntime.name)
        assertEquals(default.manifestJson(), explicit.manifestJson())
    }

    @Test
    fun `builder validation runs before the runtime sees a spec`() {
        val runtime = RecordingRuntime()
        assertFailsWith<KaitConfigurationException> {
            createAgent(runtime) {
                model = FakeModel.scripted("x")
                maxSteps = 0
            }
        }
        assertEquals(null, runtime.spec)
    }
}
