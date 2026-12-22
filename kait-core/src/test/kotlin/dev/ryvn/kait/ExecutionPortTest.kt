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
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
private data class PortOrder(val id: String)

/** One model call with a single user [prompt], offering no tools. */
internal suspend fun ModelPort.ask(prompt: String): ModelResponse =
    complete(ModelPortRequest(listOf(Message.User(prompt))))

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
            ) { input, _, _ ->
                onWrite()
                if (failWrite) error("upstream refused")
                "cancelled ${input.id}"
            }
        }.build()

    @Test
    fun `guarantee sets compare by value`() {
        assertEquals(
            ExecutionGuarantees(
                metered = true, admission = true, restrictions = true, middleware = true,
                deadlineBound = true, cancellable = true,
            ),
            ExecutionGuarantees.Managed,
        )
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = false, restrictions = false, middleware = false,
                deadlineBound = false, cancellable = true,
            ).hashCode(),
            ExecutionGuarantees.Unmanaged.hashCode(),
        )
        assertEquals(
            "ExecutionGuarantees(metered=false, admission=false, restrictions=false, middleware=false, " +
                "deadlineBound=false, cancellable=true)",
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
        assertEquals(listOf(false, false, false, false, true, false), flags.map { it.deadlineBound })
        assertEquals(listOf(false, false, false, false, false, true), flags.map { it.cancellable })
    }

    private fun <C> keyedCharge(seenKeys: MutableList<String>): ToolsBuilder<C>.() -> Unit = {
        externalTool(
            "charge", "Charge",
            parameters = buildJsonObject { put("type", "object") },
            allow = { _, _ -> ToolDecision.Allow },
            repeat = WriteRepeat.NewWrite,
        ) { _, _, key ->
            seenKeys += key
            "charged"
        }
    }

    @Test
    fun `unmanaged tool port keys a write by the caller's run id, step and index on every replay`() = runTest {
        val keys = mutableListOf<String>()
        val port = ToolsBuilder<Any?>().apply(keyedCharge(keys)).build().asUnmanagedPort(context = null, runId = "run-1")
        val call = ToolCall("call_a", "charge", buildJsonObject { })

        val first = port.call(call, step = 2, index = 1)
        val replay = port.call(call, step = 2, index = 1)
        port.call(ToolCall("call_b", "charge", buildJsonObject { }), step = 3, index = 0)

        assertEquals("call_a", first.toolCallId)
        assertEquals(first, replay)
        assertEquals(listOf("run-1:2:1", "run-1:2:1", "run-1:3:0"), keys)
    }

    @Test
    fun `unmanaged tool port needs a run id and rejects arguments that were not valid JSON`() = runTest {
        val keys = mutableListOf<String>()
        val tools = ToolsBuilder<Any?>().apply(keyedCharge(keys)).build()
        assertFailsWith<IllegalArgumentException> { tools.asUnmanagedPort(context = null, runId = " ") }
        val port = tools.asUnmanagedPort(context = null, runId = "run-1")
        assertFailsWith<IllegalArgumentException> {
            port.call(ToolCall("call_a", "charge", buildJsonObject { }), step = -1, index = 0)
        }

        val broken = port.call(
            ToolCall("call_x", "charge", buildJsonObject { }, argumentsError = "Unexpected end of input"),
            step = 0, index = 0,
        )

        assertEquals("call_x", broken.toolCallId)
        assertEquals(ToolCallOutcome.Rejected, broken.outcome)
        assertTrue("not valid JSON" in broken.text, broken.text)
        assertEquals(emptyList(), keys)
    }

    @Test
    fun `run scope tool port uses the caller's call id, step and index for the operation id`() = runTest {
        val keys = mutableListOf<String>()
        val operations = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.scripted("hi")
            tools(keyedCharge(keys))
            middleware {
                wrapToolCall { request, handler ->
                    operations += request.operationId
                    handler(request)
                }
            }
        }
        val runId = agent.runScope {
            val first = tools.call(ToolCall("call_a", "charge", buildJsonObject { }), step = 4, index = 2)
            val replay = tools.call(ToolCall("call_a", "charge", buildJsonObject { }), step = 4, index = 2)
            assertEquals("call_a", first.toolCallId)
            assertEquals("call_a", replay.toolCallId)
            runId
        }
        assertEquals(listOf("$runId:4:2", "$runId:4:2"), operations)
        assertEquals(listOf("$runId:4:2", "$runId:4:2"), keys)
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
            assertEquals("found 7", tools.call(ToolCall("call_1", "lookup", order), step = 0, index = 0).text)
        }
    }

    @Test
    fun `unmanaged model port sends the next step number on each call`() = runTest {
        val model = FakeModel.scripted("one", "two")
        val port = model.asUnmanagedPort(temperature = 0.2)
        assertEquals(ExecutionGuarantees.Unmanaged, port.guarantees)
        port.ask("first")
        port.complete(ModelPortRequest(listOf(Message.User("second"))))
        assertEquals(listOf(0, 1), model.requests.map { it.step })
        assertEquals(listOf(0.2, 0.2), model.requests.map { it.temperature })
    }

    @Test
    fun `model port request offers no tools and the port's temperature unless set, and compares by value`() {
        val spec = portTools().first().spec
        val plain = ModelPortRequest(listOf(Message.User("hi")))
        assertEquals(emptyList(), plain.tools)
        assertEquals(null, plain.temperature)
        val tuned = plain.withTools(listOf(spec)).withTemperature(0.7)
        assertEquals(listOf(spec), tuned.tools)
        assertEquals(0.7, tuned.temperature)
        assertEquals(listOf(Message.User("hi")), tuned.messages)
        assertEquals(plain.withTools(listOf(spec)).withTemperature(0.7), tuned)
        assertEquals(tuned.hashCode(), plain.withTemperature(0.7).withTools(listOf(spec)).hashCode())
        assertFalse(plain == tuned)
        assertEquals(
            "ModelPortRequest(messages=[${Message.User("hi")}], tools=[], temperature=null)",
            plain.toString(),
        )
    }

    @Test
    fun `model port request withMessages replaces only the messages`() {
        val spec = portTools().first().spec
        val tuned = ModelPortRequest(listOf(Message.User("hi"))).withTools(listOf(spec)).withTemperature(0.7)
        val next = tuned.withMessages(listOf(Message.User("hi"), Message.Assistant("hello"), Message.User("again")))
        assertEquals(listOf(Message.User("hi"), Message.Assistant("hello"), Message.User("again")), next.messages)
        assertEquals(listOf(spec), next.tools)
        assertEquals(0.7, next.temperature)
        assertEquals(listOf(Message.User("hi")), tuned.messages)
        assertEquals(tuned, next.withMessages(listOf(Message.User("hi"))))
    }

    @Test
    fun `unmanaged model port sends each request's tools and temperature, else its own temperature`() = runTest {
        val model = FakeModel.scripted("one", "two")
        val port = model.asUnmanagedPort(temperature = 0.2)
        val spec = portTools().first().spec

        port.complete(ModelPortRequest(listOf(Message.User("first"))).withTools(listOf(spec)).withTemperature(0.9))
        port.complete(ModelPortRequest(listOf(Message.User("second"))))

        assertEquals(listOf(listOf(spec), emptyList()), model.requests.map { it.tools })
        assertEquals(listOf(0.9, 0.2), model.requests.map { it.temperature })
    }

    @Test
    fun `run scope model port offers exactly the request's tools and its temperature, else the agent's`() = runTest {
        val fake = FakeModel.scripted("one", "two")
        val agent = createAgent {
            model = fake
            temperature = 0.3
            tools { readTool<PortOrder>("lookup", "Lookup") { "found ${it.id}" } }
        }

        agent.runScope {
            model.complete(ModelPortRequest(listOf(Message.User("a"))).withTools(tools.tools).withTemperature(0.7))
            model.ask("b")
        }

        assertEquals(listOf(listOf("lookup"), emptyList()), fake.requests.map { request -> request.tools.map { it.name } })
        assertEquals(listOf(0.7, 0.3), fake.requests.map { it.temperature })
        assertEquals(listOf(0, 1), fake.requests.map { it.step })
    }

    @Test
    fun `unmanaged tool port runs the allow check and passes the declared key`() = runTest {
        var writes = 0
        val port = portTools(onWrite = { writes++ }).asUnmanagedPort(context = null, runId = "run-1")
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = true, restrictions = false, middleware = false,
                deadlineBound = false, cancellable = true,
            ),
            port.guarantees,
        )
        assertTrue(port.guarantees.admission)
        assertFalse(port.guarantees.restrictions)
        assertFalse(port.guarantees.middleware)
        assertEquals(listOf("lookup", "cancel"), port.tools.map { it.name })

        val denied = port.call(ToolCall("call_0", "cancel", buildJsonObject { put("id", "0") }), step = 0, index = 0)
        assertTrue(denied.isError)
        assertEquals(ToolCallOutcome.Rejected, denied.outcome)
        assertEquals("Error: tool call denied: order 0 is locked", denied.text)
        assertEquals(0, writes)

        val done = port.call(ToolCall("call_7", "cancel", order), step = 0, index = 1)
        assertEquals("cancelled 7", done.text)
        assertEquals(ToolCallOutcome.Completed, done.outcome)
        assertEquals(1, writes)
    }

    @Test
    fun `unmanaged tool port rejects unknown tools and reports a crashed write as unknown, never failed`() = runTest {
        val port = portTools(failWrite = true).asUnmanagedPort(context = null, runId = "run-1")
        val unknown = port.call(ToolCall("call_r", "refund", order), step = 0, index = 0)
        assertEquals(ToolCallOutcome.Rejected, unknown.outcome)
        assertEquals("Error: Unknown tool 'refund'. Tools you can call: lookup, cancel.", unknown.text)

        val crashed = port.call(ToolCall("call_c", "cancel", order), step = 0, index = 1)
        assertTrue(crashed.isError)
        assertEquals(ToolCallOutcome.Unknown, crashed.outcome)
        assertEquals("call_c", crashed.toolCallId)
        assertTrue("KAIT-E123" in crashed.text && "cancel-7" in crashed.text, crashed.text)
    }

    @Test
    fun `unmanaged tool port reports a write that threw ToolException, or a read that crashed, as failed`() = runTest {
        val port = ToolsBuilder<Any?>().apply {
            readTool<PortOrder>("lookup", "Lookup") { error("index offline") }
            writeTool<PortOrder>("cancel", "Cancel", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { input, _, _ ->
                throw ToolException("cancel", "order ${input.id} is already shipped, nothing changed")
            }
        }.build().asUnmanagedPort(context = null, runId = "run-1")

        val read = port.call(ToolCall("call_l", "lookup", order), step = 0, index = 0)
        val write = port.call(ToolCall("call_c", "cancel", order), step = 0, index = 1)

        assertEquals(ToolCallOutcome.Failed, read.outcome)
        assertTrue("Tool 'lookup' failed" in read.text && "index offline" !in read.text, read.text)
        assertEquals(ToolCallOutcome.Failed, write.outcome)
        assertTrue("already shipped" in write.text, write.text)
    }
}
