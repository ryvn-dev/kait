@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private data class TenantProbeContext(val tenantId: String, val userId: String)

@Serializable
private data class TenantProbeInput(val accountId: String)

class BuilderValidationAndTenantTest {

    @Test
    fun `building without a model fails naming the fix`() {
        val error = assertFailsWith<IllegalArgumentException> { createAgent { } }

        assertTrue(error.message!!.contains("model = ..."), error.message)
    }

    @Test
    fun `builder rejects non positive step and parallel limits`() {
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                maxSteps = 0
            }
        }
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                maxParallelTools = 0
            }
        }
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                modelCallTimeout = 0.seconds
            }
        }
    }

    @Test
    fun `builder rejects negative repair and reask bounds but allows zero`() = runTest {
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                structuredRepairAttempts = -1
            }
        }
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                maxReasks = -1
            }
        }
        val agent = createAgent {
            model = FakeModel.scripted("ok")
            structuredRepairAttempts = 0
            maxReasks = 0
        }
        assertEquals("ok", agent.invoke("hi").text)
    }

    @Test
    fun `restriction names must be non blank and unique`() {
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                restrictTools(" ") { _, _ -> ToolDecision.Allow }
            }
        }
        assertFailsWith<IllegalArgumentException> {
            createAgent {
                model = FakeModel.scripted("x")
                restrictTools("tenant") { _, _ -> ToolDecision.Allow }
                restrictTools("tenant") { _, _ -> ToolDecision.Allow }
            }
        }
    }

    @Test
    fun `in memory checkpointer rejects non positive bounds and clear drops one thread`() = runTest {
        assertFailsWith<IllegalArgumentException> { InMemoryCheckpointer(maxMessages = 0) }
        assertFailsWith<IllegalArgumentException> { InMemoryCheckpointer(maxConversations = 0) }

        val checkpointer = InMemoryCheckpointer()
        checkpointer.save("tenant-a:chat", listOf(Message.User("a")))
        checkpointer.save("tenant-b:chat", listOf(Message.User("b")))
        checkpointer.clear("tenant-a:chat")

        assertEquals(emptyList(), checkpointer.load("tenant-a:chat"))
        assertEquals(listOf(Message.User("b")), checkpointer.load("tenant-b:chat"))
        assertEquals(emptyList(), checkpointer.load("never-saved"))
    }

    @Test
    fun `current behaviour - typed tenant context alone does not namespace conversation history`() = runTest {
        val model = FakeModel.scripted("first", "second")
        val agent = createAgent<TenantProbeContext> {
            this.model = model
            checkpointer = InMemoryCheckpointer()
        }

        agent.invoke("secret of tenant a", "chat", TenantProbeContext("tenant-a", "u1"))
        agent.invoke("hello from tenant b", "chat", TenantProbeContext("tenant-b", "u2"))

        val secondRequest = model.requests[1].messages.filterIsInstance<Message.User>().map { it.text }
        assertEquals(listOf("secret of tenant a", "hello from tenant b"), secondRequest)
    }

    @Test
    fun `namespaced conversation ids keep tenant histories apart`() = runTest {
        val model = FakeModel.scripted("first", "second")
        val agent = createAgent<TenantProbeContext> {
            this.model = model
            checkpointer = InMemoryCheckpointer()
        }

        agent.invoke("secret of tenant a", "tenant-a:chat", TenantProbeContext("tenant-a", "u1"))
        agent.invoke("hello from tenant b", "tenant-b:chat", TenantProbeContext("tenant-b", "u2"))

        val secondRequest = model.requests[1].messages.filterIsInstance<Message.User>().map { it.text }
        assertEquals(listOf("hello from tenant b"), secondRequest)
    }

    @Test
    fun `write allow check can deny a cross tenant account and the handler never runs`() = runTest {
        var executed = 0
        val agent = createAgent<TenantProbeContext> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("transfer", buildJsonObject { put("accountId", "tenant-b-account") }),
                FakeStep.reply("done"),
            )
            tools {
                writeTool<TenantProbeInput>(
                    "transfer",
                    "Transfer",
                    allow = { input, context ->
                        if (input.accountId.startsWith(context.tenantId)) {
                            ToolDecision.Allow
                        } else {
                            ToolDecision.Deny("account is outside ${context.tenantId}")
                        }
                    },
                ) { _, _, _ ->
                    executed += 1
                    "transferred"
                }
            }
        }

        val result = agent.invoke("transfer", context = TenantProbeContext("tenant-a", "u1"))

        assertEquals("done", result.text)
        assertEquals(0, executed)
    }
}
