@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class PortCancellationTest {
    private val call = ToolCall("call_a", "charge", buildJsonObject { })
    private val read = ToolCall("call_b", "balance", buildJsonObject { })

    private fun <C> hangingTools(started: CompletableDeferred<Unit>): ToolsBuilder<C>.() -> Unit = {
        externalTool(
            "charge", "Charge",
            parameters = buildJsonObject { put("type", "object") },
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = RepeatIsNewWrite,
        ) { _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
        externalTool(
            "balance", "Balance",
            parameters = buildJsonObject { put("type", "object") },
            writes = false,
        ) { _, _, _ ->
            started.complete(Unit)
            awaitCancellation()
        }
    }

    private suspend fun cancelMidCall(port: ToolPort, call: ToolCall, step: Int, index: Int, started: CompletableDeferred<Unit>): List<Pair<ToolCall, ToolResult>> {
        val recorded = mutableListOf<Pair<ToolCall, ToolResult>>()
        coroutineScope {
            val job = async(InterruptedWriteRecorder { c, r -> recorded += c to r }) { port.call(call, step, index) }
            started.await()
            job.cancel()
            assertFailsWith<CancellationException> { job.await() }
        }
        return recorded
    }

    private fun assertUnknown(recorded: List<Pair<ToolCall, ToolResult>>, key: String) {
        val (seen, result) = recorded.single()
        assertEquals(call, seen)
        assertEquals("call_a", result.toolCallId)
        assertEquals(ToolCallOutcome.Unknown, result.outcome)
        assertTrue(result.isError)
        assertTrue("KAIT-E123" in result.text && key in result.text, result.text)
    }

    @Test
    fun `a cancelled write through the unmanaged port is recorded as unknown before the cancellation propagates`() = runTest {
        val started = CompletableDeferred<Unit>()
        val port = ToolsBuilder<Any?>().apply(hangingTools(started)).build().asUnmanagedPort(context = null, runId = "run-1")

        assertUnknown(cancelMidCall(port, call, step = 1, index = 0, started), key = "run-1:1:0")
    }

    @Test
    fun `a cancelled write through the run scope port is recorded as unknown before the cancellation propagates`() = runTest {
        val started = CompletableDeferred<Unit>()
        val agent = createAgent {
            model = FakeModel.scripted("hi")
            tools(hangingTools(started))
        }

        val (runId, recorded) = agent.runScope { runId to cancelMidCall(tools, call, step = 4, index = 2, started) }

        assertUnknown(recorded, key = "$runId:4:2")
    }

    @Test
    fun `a cancelled read is not recorded on either port and the cancellation propagates`() = runTest {
        val unmanagedStarted = CompletableDeferred<Unit>()
        val unmanaged = ToolsBuilder<Any?>().apply(hangingTools(unmanagedStarted)).build().asUnmanagedPort(context = null, runId = "run-1")
        assertEquals(emptyList(), cancelMidCall(unmanaged, read, step = 0, index = 0, unmanagedStarted))

        val managedStarted = CompletableDeferred<Unit>()
        val agent = createAgent {
            model = FakeModel.scripted("hi")
            tools(hangingTools(managedStarted))
        }
        assertEquals(emptyList(), agent.runScope { cancelMidCall(tools, read, step = 0, index = 0, managedStarted) })
    }

    @Test
    fun `a cancelled write without a recorder still propagates the cancellation`() = runTest {
        val started = CompletableDeferred<Unit>()
        val port = ToolsBuilder<Any?>().apply(hangingTools(started)).build().asUnmanagedPort(context = null, runId = "run-1")
        coroutineScope {
            val job = async { port.call(call, step = 0, index = 0) }
            started.await()
            job.cancel()
            assertFailsWith<CancellationException> { job.await() }
        }
    }

    @Test
    fun `a write that times out inside the unmanaged port while the caller is active is unknown`() = runTest {
        val port = ToolsBuilder<Any?>().apply {
            externalTool(
                "charge", "Charge",
                parameters = buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, _ -> withTimeout(1.milliseconds) { awaitCancellation() } }
        }.build().asUnmanagedPort(context = null, runId = "run-1")

        val result = port.call(call, step = 0, index = 3)

        assertEquals(ToolCallOutcome.Unknown, result.outcome)
        assertEquals("call_a", result.toolCallId)
        assertTrue("run-1:0:3" in result.text, result.text)
    }
}
