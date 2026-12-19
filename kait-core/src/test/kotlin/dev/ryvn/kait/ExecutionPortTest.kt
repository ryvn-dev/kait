@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class PortOrder(val id: String)

class ExecutionPortTest {
    private val order = buildJsonObject { put("id", "7") }

    private fun portTools(onWrite: () -> Unit = {}, failWrite: Boolean = false): List<Tool> =
        ToolsBuilder<Any?>().apply {
            readTool<PortOrder>("lookup", "Lookup") { "found ${it.id}" }
            writeTool<PortOrder>(
                "cancel", "Cancel",
                allow = { input, _ ->
                    if (input.id == "0") ToolDecision.Deny("order 0 is locked") else ToolDecision.Allow
                },
                idempotencyKey = { input, _ -> "cancel-${input.id}" },
            ) {
                onWrite()
                if (failWrite) error("upstream refused")
                "cancelled ${it.id}"
            }
        }.build()

    @Test
    fun `guarantee sets compare by value`() {
        assertEquals(
            ExecutionGuarantees(
                metered = true, admission = true, restrictions = true, middleware = true,
                deadline = true, cancellation = true,
            ),
            ExecutionGuarantees.Managed,
        )
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = false, restrictions = false, middleware = false,
                deadline = false, cancellation = true,
            ).hashCode(),
            ExecutionGuarantees.Unmanaged.hashCode(),
        )
        assertEquals(
            "ExecutionGuarantees(metered=false, admission=false, restrictions=false, middleware=false, " +
                "deadline=false, cancellation=true)",
            ExecutionGuarantees.Unmanaged.toString(),
        )
    }

    @Test
    fun `each check is a separate flag`() {
        val flags = listOf(
            ExecutionGuarantees(true, false, false, false, false, false),
            ExecutionGuarantees(false, true, false, false, false, false),
            ExecutionGuarantees(false, false, true, false, false, false),
            ExecutionGuarantees(false, false, false, true, false, false),
            ExecutionGuarantees(false, false, false, false, true, false),
            ExecutionGuarantees(false, false, false, false, false, true),
        )
        assertEquals(flags.size, flags.toSet().size)
        assertEquals(listOf(true, false, false, false, false, false), flags.map { it.metered })
        assertEquals(listOf(false, true, false, false, false, false), flags.map { it.admission })
        assertEquals(listOf(false, false, true, false, false, false), flags.map { it.restrictions })
        assertEquals(listOf(false, false, false, true, false, false), flags.map { it.middleware })
        assertEquals(listOf(false, false, false, false, true, false), flags.map { it.deadline })
        assertEquals(listOf(false, false, false, false, false, true), flags.map { it.cancellation })
    }

    @Test
    fun `run scope ports are managed and list the agent tools`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("hi")
            tools { readTool<PortOrder>("lookup", "Lookup") { "found ${it.id}" } }
        }
        agent.runScope {
            assertEquals(ExecutionGuarantees.Managed, model.guarantees)
            assertEquals(ExecutionGuarantees.Managed, tools.guarantees)
            assertEquals(listOf("lookup"), tools.tools.map { it.name })
            assertEquals("found 7", tools.call("lookup", order).text)
        }
    }

    @Test
    fun `unmanaged model port sends the next step number on each call`() = runTest {
        val model = FakeModel.scripted("one", "two")
        val port = model.asUnmanagedPort(temperature = 0.2)
        assertEquals(ExecutionGuarantees.Unmanaged, port.guarantees)
        port.complete("first")
        port.complete(listOf(Message.User("second")))
        assertEquals(listOf(0, 1), model.requests.map { it.step })
        assertEquals(listOf(0.2, 0.2), model.requests.map { it.temperature })
    }

    @Test
    fun `unmanaged tool port runs the allow check and passes the declared key`() = runTest {
        var writes = 0
        val port = portTools(onWrite = { writes++ }).asUnmanagedPort(context = null)
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = true, restrictions = false, middleware = false,
                deadline = false, cancellation = true,
            ),
            port.guarantees,
        )
        assertTrue(port.guarantees.admission)
        assertFalse(port.guarantees.restrictions)
        assertFalse(port.guarantees.middleware)
        assertEquals(listOf("lookup", "cancel"), port.tools.map { it.name })

        val denied = port.call("cancel", buildJsonObject { put("id", "0") })
        assertTrue(denied.isError)
        assertEquals(ToolCallOutcome.Rejected, denied.outcome)
        assertEquals("Error: tool call denied: order 0 is locked", denied.text)
        assertEquals(0, writes)

        val done = port.call("cancel", order)
        assertEquals("cancelled 7", done.text)
        assertEquals(ToolCallOutcome.Completed, done.outcome)
        assertEquals(1, writes)
    }

    @Test
    fun `unmanaged tool port returns error results for unknown tools and handler failures`() = runTest {
        val port = portTools(failWrite = true).asUnmanagedPort(context = null)
        val unknown = port.call("refund", order)
        assertEquals(ToolCallOutcome.Rejected, unknown.outcome)
        assertEquals("Error: Unknown tool 'refund'.", unknown.text)

        val failed = port.call("cancel", order)
        assertTrue(failed.isError)
        assertEquals(ToolCallOutcome.Failed, failed.outcome)
        assertTrue("upstream refused" in failed.text, failed.text)
    }
}
