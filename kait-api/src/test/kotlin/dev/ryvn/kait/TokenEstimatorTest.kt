package dev.ryvn.kait

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class TokenEstimatorTest {

    @Test
    fun `approximate counts text tool calls and tool results`() {
        val messages = listOf(
            Message.System("abcd"),
            Message.User("hello"),
            Message.Assistant("ok", listOf(ToolCall("c1", "f", buildJsonObject { put("a", 1) }))),
            Message.ToolResult("c1", "done"),
        )
        assertEquals(7, TokenEstimator.Approximate.estimate(messages))
    }

    @Test
    fun `approximate rounds a partial token up`() {
        assertEquals(1, TokenEstimator.Approximate.estimate(listOf(Message.User("a"))))
        assertEquals(2, TokenEstimator.Approximate.estimate(listOf(Message.User("abcde"))))
    }

    @Test
    fun `approximate returns zero for an empty list`() {
        assertEquals(0, TokenEstimator.Approximate.estimate(emptyList()))
    }
}
