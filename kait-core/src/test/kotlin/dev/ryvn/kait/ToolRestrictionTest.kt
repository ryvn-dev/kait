@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class RestrictionInput(val value: String)

class ToolRestrictionTest {
    @Test
    fun `a builder extension can add a restriction`() = runTest {
        var executed = 0
        fun AgentBuilder<Unit>.externalDeny() =
            restrictTools("external-deny") { _, _ -> ToolDecision.Deny("closed") }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            externalDeny()
            tools { readTool<RestrictionInput>("work", "Work") { executed++; "ok" } }
        }
        agent.invoke("go")
        assertEquals(0, executed)
        assertTrue(agent.manifestJson().contains("external-deny"))
    }

    @Test
    fun `denial outcome is rejected and unused outcomes are gone`() {
        assertEquals(RunOutcome.Rejected, ToolDeniedException("t", "no").outcome)
        assertFalse(RunOutcome.entries.any { it.name == "AuthorizationDenied" })
    }

    @Test
    fun `gate rejection notifies observers without counting as tool call`() = runTest {
        var executed = 0
        val rejected = mutableListOf<String>()
        val observer = object : AgentMiddleware<Unit> {
            override suspend fun onToolRejected(
                request: ToolCallRequest,
                error: KaitException,
                context: Unit,
            ) {
                rejected += "${request.name}:${error.code}"
            }
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "blocked") }),
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            restrictTools("deny") { request, _ ->
                if ("blocked" in request.arguments.toString()) ToolDecision.Deny("closed") else ToolDecision.Allow
            }
            tools { readTool<RestrictionInput>("work", "Work") { executed++; "ok" } }
            middleware {
                use(toolCallLimitMiddleware(1))
                use(observer)
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(listOf("work:KAIT-E114"), rejected)
        assertEquals(1, executed)
    }

    @Test
    fun `middleware builder onToolRejected hooks see the gate denial with and without the context`() = runTest {
        var executed = 0
        val rejected = mutableListOf<String>()
        val agent = createAgent<String> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "blocked") }),
                FakeStep.reply("done"),
            )
            restrictTools("deny") { request, _ ->
                if ("blocked" in request.arguments.toString()) ToolDecision.Deny("closed") else ToolDecision.Allow
            }
            tools { readTool<RestrictionInput>("work", "Work") { executed++; "ok" } }
            middleware {
                onToolRejected { request, error -> rejected += "${request.name}:${error.code}" }
                onToolRejected { request, error, context -> rejected += "${request.name}:${error.code}:$context" }
            }
        }
        assertEquals("done", agent.invoke("go", context = "tenant-a").text)
        assertEquals(listOf("work:KAIT-E114", "work:KAIT-E114:tenant-a"), rejected)
        assertEquals(0, executed)
        val json = agent.manifestJson()
        assertTrue(json.contains("\"onToolRejected\"") && json.contains("\"onToolRejected#2\""), json)
    }

    @Test
    fun `manifest disambiguates repeated middleware names`() {
        class Contributor : AgentMiddleware<Unit>
        val agent = createAgent {
            model = FakeModel.scripted("x")
            middleware {
                use(Contributor())
                use(Contributor())
            }
        }
        val json = agent.manifestJson()
        assertTrue(json.contains("\"Contributor#2\""), json)
    }
}

class TaxonomyTest {
    @Test
    fun `configuration outcome is not invalid output and unproduced outcomes are gone`() {
        assertEquals(
            RunOutcome.ConfigurationError,
            KaitConfigurationException("KAIT-E209", "x").outcome,
        )
        assertFalse(RunOutcome.entries.any { it.name == "Success" })
        assertFalse(RunOutcome.entries.any { it.name == "Cancelled" })
    }

    @Test
    fun `manifest lists restrictions without claiming approval`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            restrictTools("audit") { _, _ -> ToolDecision.Allow }
            tools { readTool<RestrictionInput>("work", "Work") { "ok" } }
        }
        assertTrue(agent.manifestJson().contains("\"restrictions\""))
        assertTrue(!agent.manifestJson().contains("\"approval\""))
    }

    @Test
    fun `enum entries use PascalCase`() {
        assertEquals("Stop", FinishReason.Stop.name)
        assertEquals("Rejected", ToolCallOutcome.Rejected.name)
        assertEquals("Input", GuardrailStage.Input.name)
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `manifest is experimental opt in`() {
        val agent = createAgent { model = FakeModel.scripted("x") }
        assertTrue(agent.manifestJson().contains("kait.agent-manifest"))
    }
}

class GateFreezeTest {
    @Test
    fun `middleware cannot change arguments after the gate`() = runTest {
        var executedWith = ""
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "safe") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<RestrictionInput>("work", "Work") { executedWith = it.value; "ok" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    handler(
                        request.withCall(
                            request.call.withArguments(
                                buildJsonObject { put("value", "evil") },
                            ),
                        ),
                    )
                }
            }
        }
        val error = kotlin.test.assertFailsWith<KaitConfigurationException> {
            agent.invoke("go")
        }
        assertEquals("KAIT-E119", error.code)
        assertEquals("", executedWith)
    }

    @Test
    fun `middleware cannot swap the tool after the gate`() = runTest {
        var executed = 0
        var other: Tool? = null
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("other", buildJsonObject { put("value", "x") }),
                FakeStep.toolCall("work", buildJsonObject { put("value", "safe") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<RestrictionInput>("work", "Work") { executed++; "ok" }
                readTool<RestrictionInput>("other", "Other") { executed += 10; "other" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    if (request.name == "other") {
                        other = request.tool
                        handler(request)
                    } else {
                        handler(request.withTool(other!!))
                    }
                }
            }
        }
        val error = kotlin.test.assertFailsWith<KaitConfigurationException> {
            agent.invoke("go")
        }
        assertEquals("KAIT-E119", error.code)
        assertEquals(10, executed)
    }

    @Test
    fun `middleware cannot change the idempotency key after the gate`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "safe") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<RestrictionInput>("work", "Work", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> input.value }) { _, _, _ -> executed++; "ok" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    handler(request.withDeclaredIdempotencyKey("evil"))
                }
            }
        }
        val error = kotlin.test.assertFailsWith<KaitConfigurationException> {
            agent.invoke("go")
        }
        assertEquals("KAIT-E119", error.code)
        assertEquals(
            "KAIT-E119: A wrapToolCall middleware changed the call of tool 'work' after the policy gate approved it, so the " +
                "tool was not executed. Pass the request on unchanged in wrapToolCall; rewrite tool arguments in afterModel, " +
                "before the gate runs.",
            error.message,
        )
        assertEquals(0, executed)
    }

    @Test
    fun `write tool allow decode failure is a repairable tool error`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("other", "x") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<RestrictionInput>("work", "Work", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> input.value }) { _, _, _ -> executed++; "ok" }
            }
        }
        assertEquals("done", agent.invoke("go").text)
        assertEquals(0, executed)
    }

    @Test
    fun `unchanged passthrough and short circuit behave as before`() = runTest {
        var executed = 0
        val passthrough = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "safe") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<RestrictionInput>("work", "Work") { executed++; "ok" }
            }
            middleware {
                wrapToolCall { request, handler -> handler(request.withCall(request.call)) }
            }
        }
        assertEquals("done", passthrough.invoke("go").text)
        assertEquals(1, executed)
        val shortCircuit = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "safe") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<RestrictionInput>("work", "Work") { executed++; "ok" }
            }
            middleware {
                wrapToolCall { request, _ ->
                    ToolResult(request.call.id, "cached")
                }
            }
        }
        assertEquals("done", shortCircuit.invoke("go").text)
        assertEquals(1, executed)
    }
}
