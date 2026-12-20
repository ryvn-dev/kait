package dev.ryvn.kait.test

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Usage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame

class FakeStepValueTest {
    private fun <T : Any> assertPinned(base: T, same: T, printed: String, variants: List<T>) {
        assertNotSame(base, same)
        assertEquals(base, same)
        assertEquals(base.hashCode(), same.hashCode())
        assertEquals(printed, base.toString())
        assertFalse(base.equals(null))
        for (variant in variants) {
            assertNotEquals(base, variant, "$variant")
            assertNotEquals(variant, base, "$variant")
        }
    }

    @Test
    fun `a scripted reply compares and prints by its fields`() {
        assertPinned(
            FakeStep.Reply("hi"),
            FakeStep.Reply("hi", Usage(10, 5), FinishReason.Stop, null, null),
            "Reply(text=hi, usage=Usage(inputTokens=10, outputTokens=5), finishReason=Stop, refusal=null, chunks=null)",
            listOf(
                FakeStep.Reply("other"),
                FakeStep.Reply("hi", usage = Usage(1, 1)),
                FakeStep.Reply("hi", finishReason = FinishReason.Length),
                FakeStep.Reply("hi", refusal = "no"),
                FakeStep.Reply("hi", chunks = listOf("hi")),
            ),
        )
    }

    @Test
    fun `a scripted tool call compares and prints by its fields`() {
        val city = buildJsonObject { put("city", "Taipei") }
        assertPinned(
            FakeStep.ToolCallStep(name = "lookup"),
            FakeStep.ToolCallStep(null, "lookup", JsonObject(emptyMap()), null, "", Usage(10, 5), FinishReason.ToolCalls),
            "ToolCallStep(id=null, name=lookup, arguments={}, argumentsError=null, text=, " +
                "usage=Usage(inputTokens=10, outputTokens=5), finishReason=ToolCalls)",
            listOf(
                FakeStep.ToolCallStep(id = "call_9", name = "lookup"),
                FakeStep.ToolCallStep(name = "search"),
                FakeStep.ToolCallStep(name = "lookup", arguments = city),
                FakeStep.ToolCallStep(name = "lookup", argumentsError = "bad json"),
                FakeStep.ToolCallStep(name = "lookup", text = "checking"),
                FakeStep.ToolCallStep(name = "lookup", usage = Usage(1, 1)),
                FakeStep.ToolCallStep(name = "lookup", finishReason = FinishReason.Stop),
            ),
        )
    }

    @Test
    fun `a scripted error compares by its exception and prints it`() {
        val boom = IllegalStateException("boom")
        assertPinned(
            FakeStep.Error(boom),
            FakeStep.Error(boom),
            "Error(exception=java.lang.IllegalStateException: boom)",
            listOf(FakeStep.Error(IllegalStateException("boom"))),
        )
    }
}
