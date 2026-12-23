package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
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

@Serializable
private data class CountedCall(val id: String)

class CompletedToolCallsTest {
    private val arguments = buildJsonObject { put("id", "1") }

    private fun agent(vararg asked: String, history: Checkpointer? = null) = createAgent {
        model = FakeModel.ofSteps(*asked.map { if (it == "answer") FakeStep.reply("done") else FakeStep.toolCall(it, arguments) }.toTypedArray())
        maxSteps = 2
        checkpointer = history
        tools {
            readTool<CountedCall>("look", "Looks") { "seen" }
            readTool<CountedCall>("fails", "Fails") { throw ToolException("fails", "nothing there") }
            readTool<CountedCall>("refuses", "Refuses in its handler") { throw ToolDeniedException("refuses", "not yours") }
            writeTool<CountedCall>("denied", "Is denied", allow = { _, _ -> ToolDecision.Deny("no") }, idempotencyKey = { call, _ -> call.id }) { _, _, _ -> "ran" }
            writeTool<CountedCall>("lost", "Loses its answer", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { call, _ -> call.id }) { _, _, _ ->
                throw IllegalStateException("the connection dropped")
            }
            writeTool<CountedCall>("keyless", "Has no key", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> throw IllegalStateException("no key") }) { _, _, _ -> "ran" }
        }
    }

    @Test
    fun `a call that ran is named whatever came of it, and one that was refused is not`() = runTest {
        val expected = mapOf(
            "look" to listOf("look"),
            "fails" to listOf("fails"),
            "lost" to listOf("lost"),
            "refuses" to emptyList(),
            "denied" to emptyList(),
            "keyless" to emptyList(),
            "missing" to emptyList(),
        )
        val named = expected.keys.associateWith { tool ->
            assertFailsWith<MaxStepsExceededException>(tool) { agent(tool, "look").invoke("go") }.completedToolCalls
        }
        assertEquals(expected, named)
    }

    @Test
    fun `the calls of the last round and of earlier turns are not named`() = runTest {
        val agent = agent("fails", "answer", "look", "look", history = InMemoryCheckpointer())
        agent.invoke("first", conversationId = "c1")
        val stopped = assertFailsWith<MaxStepsExceededException> { agent.invoke("second", conversationId = "c1") }
        assertEquals(listOf("look"), stopped.completedToolCalls)
    }
}
