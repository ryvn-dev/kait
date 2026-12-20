@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExternalToolFactoryTest {
    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("id") { put("type", "string") }
        }
    }

    @Test
    fun `external write without allow fails closed at registration`() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent {
                model = FakeModel.scripted("ok")
                tools {
                    externalTool("remote_write", "Remote write", schema) { _, _, _ -> "done" }
                }
            }
        }
        assertEquals("KAIT-E211", error.code)
    }

    @Test
    fun `external tool runs through the same gate`() = runTest {
        var executions = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("remote_write", buildJsonObject { put("id", "1") }),
            FakeStep.reply("denied"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                externalTool(
                    "remote_write", "Remote write", schema,
                    allow = { _, _ -> ToolDecision.Deny("not approved") },
                    idempotencyKey = { _, _ -> "intent-1" },
                ) { _, _, _ ->
                    executions++
                    "done"
                }
            }
        }
        agent.invoke("write")
        assertEquals(0, executions)
    }

    @Test
    fun `trusted read declaration can register external read tool`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("remote_read", buildJsonObject { put("id", "1") }),
            FakeStep.reply("found"),
        )
        val agent = createAgent {
            this.model = model
            tools {
                externalTool(
                    "remote_read", "Remote read", schema, writes = false,
                ) { arguments, _, _ -> "read ${arguments["id"]}" }
            }
        }
        assertEquals("found", agent.invoke("read").text)
    }
}
