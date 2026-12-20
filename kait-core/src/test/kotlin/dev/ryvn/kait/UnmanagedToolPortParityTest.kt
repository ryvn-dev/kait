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
import kotlin.test.assertSame

@Serializable
private data class ParityOrder(val id: String)

class UnmanagedToolPortParityTest {
    private var failure: Throwable = IllegalStateException("unset")

    private val definitions: ToolsBuilder<Unit>.() -> Unit = {
        readTool<ParityOrder>("lookup", "Look up an order") { throw failure }
        writeTool<ParityOrder>(
            "charge", "Charge an order",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { input, _ -> "charge-${input.id}" },
        ) { _, _, _ -> throw failure }
    }

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        tools(definitions)
    }

    private val unmanaged = ToolsBuilder<Unit>().apply(definitions).build().asUnmanagedPort(Unit, "run-p")

    private fun describe(outcome: Result<ToolResult>): String = outcome.fold(
        onSuccess = { "${it.toolCallId}|${it.isError}|${it.outcome}|${it.text}" },
        onFailure = { "threw ${it::class.qualifiedName}: ${it.message}" },
    )

    @Test
    fun `the unmanaged tool port maps every tool failure like the managed port`() = runTest {
        val failures = listOf(
            IllegalStateException("upstream refused"),
            AssertionError("invariant broken"),
            NotImplementedError("not written yet"),
            StackOverflowError(),
            ToolException("charge", "card declined"),
            ToolDeniedException("charge", "over the daily limit"),
            UnknownToolOutcomeException("charge", "charge-7"),
            KaitConfigurationException("KAIT-E118", "blank key"),
            OutOfMemoryError("test heap"),
            NoClassDefFoundError("acme/Missing"),
        )
        for (thrown in failures) {
            failure = thrown
            for (tool in listOf("lookup", "charge")) {
                val call = ToolCall("c1", tool, buildJsonObject { put("id", "7") })
                val viaManaged = runCatching { agent.runScope { tools.call(call, step = 0, index = 0) } }
                val viaUnmanaged = runCatching { unmanaged.call(call, step = 0, index = 0) }
                val label = "$tool throwing $thrown"
                assertEquals(describe(viaManaged), describe(viaUnmanaged), label)
                viaUnmanaged.exceptionOrNull()?.let { assertSame(thrown, it, label) }
            }
        }
    }
}
