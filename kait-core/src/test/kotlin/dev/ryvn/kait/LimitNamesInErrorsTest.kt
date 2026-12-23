@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class LimitedLook(val id: String)

class LimitNamesInErrorsTest {
    private fun agent(limits: List<AgentMiddleware<Unit>>) = createAgent {
        model = FakeModel.ofSteps(*Array(3) { FakeStep.toolCall("look", buildJsonObject { put("id", "1") }) })
        tools { readTool<LimitedLook>("look", "Looks") { "seen" } }
        middleware { for (limit in limits) use(limit) }
    }

    private fun Agent<Unit>.declaredLimits(): List<String> =
        manifest().getValue("limits").jsonObject.getValue("declared").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }

    private suspend fun assertNamed(name: String, start: String, vararg limits: AgentMiddleware<Unit>) {
        val agent = agent(limits.toList())
        val stopped = assertFailsWith<LimitExceededException> { agent.stream("go", Unit, "r1", null).toList() }
        assertTrue(stopped.message!!.startsWith(start), stopped.message)
        assertTrue("'$name'" in start && name in agent.declaredLimits(), "$name is not in ${agent.declaredLimits()}")
    }

    @Test
    fun `of several limits the one that was reached is named as the manifest names it`() = runTest {
        assertNamed(
            "modelCalls#2",
            "KAIT-E102: Model call limit of 1 reached in run 'r1' ('modelCalls#2', set by modelCallLimitMiddleware), so the next " +
                "call was not made. ",
            modelCallLimitMiddleware(9), toolCallLimitMiddleware(9), modelCallLimitMiddleware(1),
        )
        assertNamed(
            "toolCalls#2",
            "KAIT-E102: Tool call limit of 1 reached in run 'r1' ('toolCalls#2', set by toolCallLimitMiddleware), so the next " +
                "call did not run. ",
            toolCallLimitMiddleware(9), toolCallLimitMiddleware("look", 9), toolCallLimitMiddleware(1),
        )
        assertNamed(
            "toolCalls:look#2",
            "KAIT-E102: Tool call limit of 1 for tool 'look' reached in run 'r1' ('toolCalls:look#2', set by " +
                "toolCallLimitMiddleware), so its next call did not run. ",
            toolCallLimitMiddleware("look", 9), toolCallLimitMiddleware(9), toolCallLimitMiddleware("look", 1),
        )
    }

    @Test
    fun `a run scope and its child scope name the limit too`() = runTest {
        val agent = agent(listOf(modelCallLimitMiddleware(9), modelCallLimitMiddleware(1)))
        var childId = ""
        val inScope = assertFailsWith<LimitExceededException> { agent.runScope { repeat(2) { model.ask("x") } } }
        val inChild = assertFailsWith<LimitExceededException> {
            agent.runScope { childScope { childId = runId; repeat(2) { model.ask("x") } } }
        }
        assertTrue("('modelCalls#2', set by modelCallLimitMiddleware)" in inScope.message!!, inScope.message)
        assertTrue("in run '$childId' ('modelCalls#2', set by modelCallLimitMiddleware)" in inChild.message!!, inChild.message)
    }

    @Test
    fun `the next step names the cause before the limit to raise`() = runTest {
        for ((limit, parameter) in listOf(
            modelCallLimitMiddleware<Unit>(1) to "maxModelCalls in modelCallLimitMiddleware(maxModelCalls)",
            toolCallLimitMiddleware<Unit>(1) to "maxToolCalls in toolCallLimitMiddleware(maxToolCalls)",
            toolCallLimitMiddleware<Unit>("look", 1) to "maxToolCalls in toolCallLimitMiddleware(tool, maxToolCalls)",
        )) {
            val stopped = assertFailsWith<LimitExceededException> { agent(listOf(limit)).invoke("go") }
            assertEquals(
                "Find out what the calls asked for: a tool that keeps answering with an error, or a call repeated after a good " +
                    "result, needs that fixed. Raise $parameter only when the task needs more calls.",
                stopped.message!!.substringAfter("so ").substringAfter(". "),
            )
        }
    }
}
