package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLog
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class HookSkuInput(val sku: String)

/** A failing tool is reported once: one WARN line by default, or the `onToolError` hook in its place. */
@OptIn(ExperimentalKaitApi::class)
class ToolErrorHookTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun failures(): List<CapturedLog> =
        CapturedLogs.from("dev.ryvn.kait.core.ToolCalls").filter { it.level == Level.WARN }

    private fun agent(
        failure: Throwable,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        configure: AgentBuilder<Unit>.() -> Unit = {},
    ) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("sku", "sku-secret-42") }),
            FakeStep.reply("done"),
        )
        tools { readTool<HookSkuInput>("lookup", "Looks up a SKU", retry) { throw failure } }
        configure()
    }

    @Test
    fun `a ToolException the model reads is logged once at WARN without its arguments`() = runTest {
        agent(ToolException("lookup", "SKU sku-secret-42 is not stocked")).invoke("look it up")
        val line = failures().single()
        assertEquals("lookup", line.keyValues["tool"])
        assertEquals("KAIT-E104", line.keyValues["code"])
        assertFalse("sku-secret-42" in line.message + line.keyValues + line.throwable?.message, line.toString())
    }

    @Test
    fun `a failure that ran out of retries is one WARN line, not two`() = runTest {
        agent(IllegalStateException("inventory host down"), ToolRetryPolicy.Transient(2, 1.milliseconds)).invoke("look it up")
        val lines = failures().filter { it.keyValues["tool"] == "lookup" }
        assertEquals(1, lines.size, lines.toString())
        assertIs<IllegalStateException>(lines.single().throwable)
    }

    @Test
    fun `onToolError gets the tool name and failure and replaces the WARN line`() = runTest {
        val seen = mutableListOf<Pair<String, Throwable>>()
        val failure = IllegalStateException("inventory host down")
        val result = agent(failure) { onToolError = { name, error -> seen += name to error } }.invoke("look it up")
        assertEquals("done", result.text)
        assertEquals(listOf("lookup" to failure), seen.map { (name, error) -> name to (error.cause ?: error) })
        assertTrue(failures().isEmpty(), failures().toString())
    }

    @Test
    fun `with throwOnToolError the caller gets the failure and onToolError is not called`() = runTest {
        val seen = mutableListOf<String>()
        val agent = agent(IllegalStateException("inventory host down")) {
            throwOnToolError = true
            onToolError = { name, _ -> seen += name }
        }
        assertFailsWith<ToolException> { agent.invoke("look it up") }
        assertEquals(emptyList(), seen)
        assertTrue(failures().isEmpty(), failures().toString())
    }
}
