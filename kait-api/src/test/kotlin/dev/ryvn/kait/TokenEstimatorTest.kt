@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TokenEstimatorTest {

    @Test
    fun `approximate counts text tool calls and tool results`() {
        val messages = listOf(
            Message.System("abcd"),
            Message.User("hello"),
            Message.Assistant("ok", listOf(ToolCall("c1", "f", buildJsonObject { put("a", 1) }))),
            Message.ToolOutput("c1", "done"),
        )
        assertEquals(7, TokenEstimator.Approximate.estimate(messages))
    }

    @Test
    fun `approximate rounds a partial token up`() {
        assertEquals(1, TokenEstimator.Approximate.estimate(listOf(Message.User("a"))))
        assertEquals(2, TokenEstimator.Approximate.estimate(listOf(Message.User("abcde"))))
    }

    @Test
    fun `a user message with a file counts more than its text alone`() {
        val alone = TokenEstimator.Approximate.estimate(listOf(Message.User("What is this?")))
        for (type in listOf("image/png", "application/pdf", "audio/wav", "audio/mpeg")) {
            val file = FileContentPart("a".repeat(64), 5_000_000, type)
            val withFile = TokenEstimator.Approximate.estimate(listOf(Message.User("What is this?", listOf(file))))
            assertTrue(withFile > alone + 1_000, "$type: $withFile over $alone")
        }
    }

    @Test
    fun `approximate returns zero for an empty list`() {
        assertEquals(0, TokenEstimator.Approximate.estimate(emptyList()))
    }
}
