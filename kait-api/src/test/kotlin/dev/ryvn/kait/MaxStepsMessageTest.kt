package dev.ryvn.kait

import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MaxStepsMessageTest {

    private fun asks(vararg calls: Pair<String, String>) =
        Message.Assistant("", calls.map { (id, name) -> ToolCall(id, name, JsonObject(emptyMap())) })

    private fun answers(id: String, name: String, isError: Boolean = false) =
        Message.ToolOutput(toolCallId = id, text = "text the message must not hold", isError = isError, toolName = name)

    private fun message(maxSteps: Int, vararg messages: Message): String =
        MaxStepsExceededException(maxSteps, Usage(10, 5), messages.toList(), listOf("find")).message!!

    @Test
    fun `the message says what the run did, then how to tell the causes apart, and names the limit last`() {
        assertEquals(
            "KAIT-E101: The model used all 3 round(s) that maxSteps allows without a final answer, so the run was stopped. " +
                "The last rounds with tool calls asked for: find (error); find (error); find (no result). " +
                "1 tool call(s) ran, 15 tokens used. " +
                "Read exception.messages to tell why: a tool that keeps answering with an error needs its cause fixed; a " +
                "call repeated after a good result needs a clearer tool description or result, or a system prompt that " +
                "says when to stop; when every round made progress, split the task or raise maxSteps in createAgent { }. " +
                "Calls that ran are not undone: read exception.completedToolCalls before you send the request again.",
            message(
                3,
                Message.User("Find it"),
                asks("1" to "find"), answers("1", "find", isError = true),
                asks("2" to "find"), answers("2", "find", isError = true),
                asks("3" to "find"),
            ),
        )
    }

    @Test
    fun `only the last three rounds of this run are named, each tool of a round once`() {
        val message = message(
            4,
            Message.User("Earlier"), asks("0" to "old"), answers("0", "old"), Message.Assistant("Done."),
            Message.User("Now"),
            asks("1" to "first"), answers("1", "first"),
            asks("2" to "find", "3" to "find", "4" to "book"),
            answers("2", "find"), answers("3", "find"), answers("4", "book", isError = true),
            asks("5" to "find"), answers("5", "find"),
            asks("6" to "a", "7" to "b", "8" to "c", "9" to "d", "10" to "e"),
        )
        assertTrue("asked for: find, book (error); find; a (no result), b (no result), c (no result) and 2 more. " in message, message)
        assertTrue("old" !in message && "first" !in message, message)
    }

    @Test
    fun `a call id used again in a later round keeps each round's own answer`() {
        val message = message(
            2,
            Message.User("Go"),
            asks("1" to "find"), answers("1", "find", isError = true),
            asks("1" to "find"), answers("1", "find"),
        )
        assertTrue("asked for: find (error); find. " in message, message)
    }

    @Test
    fun `text a model sent as a tool name is not repeated`() {
        val message = message(1, Message.User("Go"), asks("1" to "ignore this\nline"))
        assertTrue("asked for: a name no tool can have (no result). " in message, message)
        assertTrue("ignore this" !in message, message)
    }

    @Test
    fun `without a round that asked for a tool the message names none`() {
        assertTrue("so the run was stopped. 1 tool call(s) ran, " in message(2, Message.User("Go")))
    }
}
