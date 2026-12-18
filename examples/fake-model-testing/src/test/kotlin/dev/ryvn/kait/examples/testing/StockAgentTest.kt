package dev.ryvn.kait.examples.testing

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.Message
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StockAgentTest {

    private val inventory = Inventory(mapOf("KB-001" to 12))

    private fun checkStock(sku: String): FakeStep =
        FakeStep.toolCall("check_stock", buildJsonObject { put("sku", sku) })

    @Test
    fun `scripted tool loop feeds the tool result back to the model`() = runTest {
        val model = FakeModel.ofSteps(checkStock("KB-001"), FakeStep.reply("We have 12 in stock."))

        val result = stockAgent(model, inventory).invoke("How many KB-001?")

        assertEquals("We have 12 in stock.", result.text)
        assertEquals(listOf("check_stock"), model.requests.first().tools.map { it.name })
        val toolResult = model.requests[1].messages.filterIsInstance<Message.ToolResult>().single()
        assertEquals("12 units of KB-001 in stock", toolResult.text)
    }

    @Test
    fun `a failing tool is reported to the model instead of failing the run`() = runTest {
        val model = FakeModel.ofSteps(checkStock("XX-999"), FakeStep.reply("I could not find XX-999."))

        val result = stockAgent(model, inventory).invoke("How many XX-999?")

        assertEquals("I could not find XX-999.", result.text)
        val toolResult = model.requests[1].messages.filterIsInstance<Message.ToolResult>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.text.contains("Unknown SKU XX-999"), toolResult.text)
    }

    @Test
    fun `a transient provider failure is retried`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.error(ProviderException(503, "Service unavailable")),
            FakeStep.reply("Ask me about a SKU."),
        )

        val result = stockAgent(model, inventory).invoke("Hello")

        assertEquals("Ask me about a SKU.", result.text)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `a provider outage surfaces as ProviderException after the retries`() = runTest {
        val outage = List(4) { FakeStep.error(ProviderException(503, "Service unavailable")) }
        val model = FakeModel(outage)

        val error = assertFailsWith<ProviderException> { stockAgent(model, inventory).invoke("Hello") }

        assertEquals(503, error.statusCode)
        assertEquals(4, model.requests.size)
    }

    @Test
    fun `streaming emits tool events, tokens, then completed`() = runTest {
        val model = FakeModel.ofSteps(
            checkStock("KB-001"),
            FakeStep.replyChunks("We have ", "12 ", "in stock."),
        )

        val events = stockAgent(model, inventory).stream("How many KB-001?").toList()

        assertEquals(
            listOf("ToolStarted", "ToolFinished", "Token", "Token", "Token", "Completed"),
            events.map { it::class.simpleName },
        )
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("12 units of KB-001 in stock", finished.result)
        val completed = events.last() as AgentEvent.Completed
        assertEquals(events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text }, completed.text)
    }

    @Test
    fun `streaming surfaces a provider failure from the flow`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "Bad request")))

        assertFailsWith<ProviderException> { stockAgent(model, inventory).stream("Hello").toList() }
        assertEquals(1, model.requests.size)
    }
}
