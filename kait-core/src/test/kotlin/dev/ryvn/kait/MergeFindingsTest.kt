@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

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
private data class MergeInput(val value: String)

class MergeFindingsTest {
    @Test
    fun `middleware outside core can contribute a policy`() = runTest {
        var executed = 0
        val contributor = object : AgentMiddleware<Unit> {
            override val policies: List<ToolPolicy<Unit>> = listOf(
                ToolPolicy("external-deny") { _, _ -> PolicyDecision.Deny("closed") },
            )
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            tools { tool<MergeInput>("work", "Work") { executed++; "ok" } }
            middleware { use(contributor) }
        }
        agent.invoke("go")
        assertEquals(0, executed)
        assertTrue(agent.manifestJson().contains("external-deny"))
    }

    @Test
    fun `approval denial outcome is policy rejected and unused outcome is gone`() {
        assertEquals(RunOutcome.PolicyRejected, ToolApprovalDeniedException("t").outcome)
        assertFalse(RunOutcome.entries.any { it.name == "AuthorizationDenied" })
    }

    @Test
    fun `gate rejection notifies observers without counting as tool call`() = runTest {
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
                FakeStep.toolCall("work", buildJsonObject { put("value", "v") }),
                FakeStep.reply("done"),
            )
            policy("deny") { _, _ -> PolicyDecision.Deny("closed") }
            tools { tool<MergeInput>("work", "Work") { "ok" } }
            middleware {
                use(toolCallLimitMiddleware(1))
                use(observer)
            }
        }
        agent.invoke("go")
        assertEquals(listOf("work:KAIT-E115"), rejected)
    }

    @Test
    fun `manifest disambiguates repeated middleware and policy names`() {
        class Contributor : AgentMiddleware<Unit> {
            override val policies: List<ToolPolicy<Unit>> = listOf(
                ToolPolicy("audit") { _, _ -> PolicyDecision.Allow },
            )
        }
        val agent = createAgent {
            model = FakeModel.scripted("x")
            middleware {
                use(Contributor())
                use(Contributor())
            }
        }
        val json = agent.manifestJson()
        assertTrue(json.contains("\"audit\""), json)
        assertTrue(json.contains("\"audit#2\""), json)
        assertTrue(json.contains("\"Contributor#2\""), json)
    }
}

class TaxonomyTest {
    @Test
    fun `configuration outcome is not invalid output and unproduced outcomes are gone`() {
        assertEquals(
            RunOutcome.ConfigurationError,
            KaitConfigurationException("KAIT-E203", "x").outcome,
        )
        assertFalse(RunOutcome.entries.any { it.name == "Success" })
        assertFalse(RunOutcome.entries.any { it.name == "Cancelled" })
    }

    @Test
    fun `manifest approval is not required by an unrelated policy`() {
        val agent = createAgent {
            model = FakeModel.scripted("x")
            policy("audit") { _, _ -> PolicyDecision.Allow }
            tools { tool<MergeInput>("work", "Work") { "ok" } }
        }
        assertTrue(agent.manifestJson().contains("\"approval\": \"not_required\""))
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
        assertTrue(agent.manifestJson().contains("kait.capability-manifest"))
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
                tool<MergeInput>("work", "Work") { executedWith = it.value; "ok" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    handler(
                        request.copy(
                            call = request.call.copy(
                                arguments = buildJsonObject { put("value", "evil") },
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
                tool<MergeInput>("work", "Work") { executed++; "ok" }
                tool<MergeInput>("other", "Other") { executed += 10; "other" }
            }
            middleware {
                wrapToolCall { request, handler ->
                    if (request.name == "other") {
                        other = request.tool
                        handler(request)
                    } else {
                        handler(request.copy(tool = other!!))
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
                capability<MergeInput>("work", "Work") {
                    authorization { true }
                    idempotencyKey { it.value }
                    execute { executed++; "ok" }
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    handler(request.copy(declaredIdempotencyKey = "evil"))
                }
            }
        }
        val error = kotlin.test.assertFailsWith<KaitConfigurationException> {
            agent.invoke("go")
        }
        assertEquals("KAIT-E119", error.code)
        assertTrue(error.message.orEmpty().contains("afterModel"))
        assertEquals(0, executed)
    }

    @Test
    fun `capability authorization decode failure is a repairable tool error`() = runTest {
        var executed = 0
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("work", buildJsonObject { put("other", "x") }),
                FakeStep.reply("done"),
            )
            tools {
                capability<MergeInput>("work", "Work") {
                    authorization { true }
                    idempotencyKey { it.value }
                    execute { executed++; "ok" }
                }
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
                tool<MergeInput>("work", "Work") { executed++; "ok" }
            }
            middleware {
                wrapToolCall { request, handler -> handler(request.copy()) }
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
                tool<MergeInput>("work", "Work") { executed++; "ok" }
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
