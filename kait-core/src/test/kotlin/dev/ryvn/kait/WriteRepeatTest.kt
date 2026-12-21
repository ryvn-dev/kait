package dev.ryvn.kait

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

@Serializable
private data class RepeatOrder(val order: String)

/** `repeat = WriteRepeat.NewWrite` declares a write with no key derived from the call, in place of a key function. */
class WriteRepeatTest {
    private val cancelO1 = buildJsonObject { put("order", "o-1") }
    private val allowAll: suspend (RepeatOrder, Unit) -> ToolDecision = { _, _ -> ToolDecision.Allow }

    @Test
    fun `a writeTool with repeat NewWrite runs as a write whose key is the operation id`() = runTest {
        val keys = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("cancel", cancelO1), FakeStep.reply("Done."))
            tools {
                writeTool<RepeatOrder>("cancel", "Cancel an order", allow = allowAll, repeat = WriteRepeat.NewWrite) { input, _, key ->
                    keys += key
                    "cancelled ${input.order}"
                }
            }
        }
        val result = agent.invoke("Cancel o-1")
        assertEquals("Done.", result.text)
        assertEquals(listOf("${result.runId}:0:0"), keys)
        val tool = ToolsBuilder<Unit>().apply {
            writeTool<RepeatOrder>("cancel", "Cancel an order", allow = allowAll, repeat = WriteRepeat.NewWrite) { _, _, _ -> "ok" }
        }.build().single()
        assertTrue(tool.writes)
    }

    @Test
    fun `a transient retry with repeat NewWrite fails registration with KAIT-E209 naming repeat`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Unit>().writeTool<RepeatOrder>(
                "cancel", "Cancel an order",
                allow = allowAll,
                repeat = WriteRepeat.NewWrite,
                retry = ToolRetryPolicy.Transient(maxAttempts = 2),
            ) { _, _, _ -> "cancelled" }
        }
        assertEquals("KAIT-E209", error.code)
        assertTrue("repeat = WriteRepeat.NewWrite" in error.message.orEmpty(), error.message)
    }

    @Test
    @OptIn(ExperimentalKaitApi::class)
    fun `an approval write and an external write take repeat NewWrite too`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            writeTool<RepeatOrder>(
                "cancel", "Cancel an order",
                allow = allowAll,
                repeat = WriteRepeat.NewWrite,
                approval = requireApproval(
                    principal = { _, _ -> "alice" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { input, _ -> input.order },
                    approvers = { _, _ -> true },
                    expiresIn = kotlin.time.Duration.parse("1h"),
                ),
            ) { _, _, _ -> "cancelled" }
            externalTool(
                "refund", "Refund an order",
                buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
            ) { _, _, key -> key }
        }
        val (cancel, refund) = tools.build()
        assertTrue(cancel.writes && refund.writes)
        val managed = tools.buildManaged().single { it.name == "refund" }
        val first = managed.call(buildJsonObject {}, Unit)
        val second = managed.call(buildJsonObject {}, Unit)
        assertTrue(first.startsWith("external:refund:") && first != second, "$first $second")
    }

    @Test
    @OptIn(ExperimentalKaitApi::class)
    fun `an external write with no key choice names repeat NewWrite in KAIT-E211`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Unit>().externalTool(
                "refund", "Refund an order",
                buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
            ) { _, _, _ -> "refunded" }
        }
        assertEquals("KAIT-E211", error.code)
        assertTrue("repeat = WriteRepeat.NewWrite" in error.message.orEmpty(), error.message)
    }
}
