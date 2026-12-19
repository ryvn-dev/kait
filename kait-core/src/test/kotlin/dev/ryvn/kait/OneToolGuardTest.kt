package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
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
        if (restrict != null) restrictTools("first", restrict)
        if (secondRestrict != null) restrictTools("second", secondRestrict)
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
        val result = agent(executed, allow = { _, _ -> ToolDecision.Deny("not your store") }).invoke("cancel")
        assertEquals(emptyList(), executed)
        val denial = result.messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals("Error: tool call denied: not your store", denial.text)
        assertTrue(denial.isError)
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

    @Test
    fun `restrictTools denies read and write tools`() = runTest {
        val readExecuted = mutableListOf<String>()
        val readResult = agent(
            readExecuted,
            allow = { _, _ -> ToolDecision.Allow },
            restrict = { _, _ -> ToolDecision.Deny("frozen") },
            toolName = "get_sales",
        ).invoke("sales")
        assertEquals(emptyList(), readExecuted)
        assertEquals(
            "Error: tool call denied: frozen",
            readResult.messages.filterIsInstance<Message.ToolResult>().single().text,
        )
        val writeExecuted = mutableListOf<String>()
        agent(
            writeExecuted,
            allow = { _, _ -> ToolDecision.Allow },
            restrict = { _, _ -> ToolDecision.Deny("frozen") },
        ).invoke("cancel")
        assertEquals(emptyList(), writeExecuted)
    }

    @Test
    fun `first restrict deny stops later restrictions`() = runTest {
        val executed = mutableListOf<String>()
        var secondCalled = false
        agent(
            executed,
            allow = { _, _ -> ToolDecision.Allow },
            restrict = { _, _ -> ToolDecision.Deny("first") },
            secondRestrict = { _, _ -> secondCalled = true; ToolDecision.Allow },
        ).invoke("cancel")
        assertEquals(emptyList(), executed)
        assertEquals(false, secondCalled)
    }

    @Test
    fun `restrict allow never revives a writeTool deny`() = runTest {
        val executed = mutableListOf<String>()
        val result = agent(
            executed,
            allow = { _, _ -> ToolDecision.Deny("owner only") },
            restrict = { _, _ -> ToolDecision.Allow },
        ).invoke("cancel")
        assertEquals(emptyList(), executed)
        assertTrue(result.text.isNotEmpty())
    }
}
