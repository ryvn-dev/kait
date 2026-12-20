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
    fun `each with function changes one field of a scripted step`() {
        val reply = FakeStep.Reply("hi", Usage(1, 2), FinishReason.Stop, "no", listOf("h", "i"))
        assertEquals(FakeStep.Reply("other", Usage(1, 2), FinishReason.Stop, "no", listOf("h", "i")), reply.withText("other"))
        assertEquals(FakeStep.Reply("hi", Usage(3, 4), FinishReason.Stop, "no", listOf("h", "i")), reply.withUsage(Usage(3, 4)))
        assertEquals(FakeStep.Reply("hi", Usage(1, 2), FinishReason.Length, "no", listOf("h", "i")), reply.withFinishReason(FinishReason.Length))
        assertEquals(FakeStep.Reply("hi", Usage(1, 2), FinishReason.Stop, null, listOf("h", "i")), reply.withRefusal(null))
        assertEquals(FakeStep.Reply("hi", Usage(1, 2), FinishReason.Stop, "no", null), reply.withChunks(null))

        val city = buildJsonObject { put("city", "Taipei") }
        val step = FakeStep.ToolCallStep("call_1", "lookup", city, "bad", "checking", Usage(1, 2), FinishReason.ToolCalls)
        fun step(
            id: String? = "call_1",
            name: String = "lookup",
            arguments: JsonObject = city,
            argumentsError: String? = "bad",
            text: String = "checking",
            usage: Usage = Usage(1, 2),
            finishReason: FinishReason = FinishReason.ToolCalls,
        ) = FakeStep.ToolCallStep(id, name, arguments, argumentsError, text, usage, finishReason)
        assertEquals(step(id = null), step.withId(null))
        assertEquals(step(name = "search"), step.withName("search"))
        assertEquals(step(arguments = JsonObject(emptyMap())), step.withArguments(JsonObject(emptyMap())))
        assertEquals(step(argumentsError = null), step.withArgumentsError(null))
        assertEquals(step(text = ""), step.withText(""))
        assertEquals(step(usage = Usage(3, 4)), step.withUsage(Usage(3, 4)))
        assertEquals(step(finishReason = FinishReason.Stop), step.withFinishReason(FinishReason.Stop))
        assertEquals(step(), step)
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
