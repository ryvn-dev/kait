package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class GuardInput(val storeId: String)

class OneToolGuardTest {

    private fun agent(
        executed: MutableList<String>,
        allow: suspend (GuardInput, Unit) -> ToolDecision,
        restrict: (suspend (ToolCallRequest, Unit) -> ToolDecision)? = null,
        secondRestrict: (suspend (ToolCallRequest, Unit) -> ToolDecision)? = null,
        toolName: String = "cancel_order",
    ): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall(toolName, buildJsonObject { put("storeId", "s1") }),
            FakeStep.reply("done"),
        )
        tools {
            readTool<GuardInput>("get_sales", "Read sales") { _, _ -> executed += "read"; "sales" }
            writeTool<GuardInput>(
                "cancel_order",
                "Cancel an order",
                allow = allow,
            ) { _, _ -> executed += "write"; "cancelled" }
        }
    }

    @Test
    fun `writeTool executes when allow permits`() = runTest {
        val executed = mutableListOf<String>()
        val result = agent(executed, allow = { _, _ -> ToolDecision.Allow }).invoke("cancel")
        assertEquals("done", result.text)
        assertEquals(listOf("write"), executed)
    }

    @Test
    fun `writeTool deny never executes`() = runTest {
        val executed = mutableListOf<String>()
        agent(executed, allow = { _, _ -> ToolDecision.Deny("not your store") }).invoke("cancel")
        assertEquals(emptyList(), executed)
    }

    @Test
    fun `writeTool allow failure is fail closed`() = runTest {
        val executed = mutableListOf<String>()
        agent(executed, allow = { _, _ -> error("policy service down") }).invoke("cancel")
        assertEquals(emptyList(), executed)
    }

    @Test
    fun `readTool executes without a guard`() = runTest {
        val executed = mutableListOf<String>()
        agent(executed, allow = { _, _ -> ToolDecision.Deny("no") }, toolName = "get_sales")
            .invoke("sales")
        assertEquals(listOf("read"), executed)
    }

}
