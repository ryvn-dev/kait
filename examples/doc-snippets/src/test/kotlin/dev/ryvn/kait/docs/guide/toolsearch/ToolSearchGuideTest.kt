@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.toolsearch

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.ToolMatcher
import dev.ryvn.kait.middleware.toolSearchMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
class OrderId(val id: String)

private object Orders {
    fun read(id: String) = "order $id"
}

private val orders = Orders

// region order-desk
fun orderDesk(model: ChatModel, imported: List<Tool>): SimpleAgent = createAgent {
    this.model = model
    tools { readTool<OrderId>("get_order", "Reads one order") { order -> orders.read(order.id) } } // always in the list
    middleware { use(toolSearchMiddleware { addAll(imported) }) } // found by search
}
// endregion

// region by-meaning
/** [likeness] asks your embedding model how close two texts are, from 0 to 1. */
class ByMeaning(private val likeness: suspend (String, String) -> Double) : ToolMatcher {
    override suspend fun match(query: String, tools: List<Tool>): List<Tool> =
        tools.map { tool -> tool to likeness(query, tool.description) }
            .filter { (_, score) -> score > 0.5 }
            .sortedByDescending { (_, score) -> score }
            .map { (tool, _) -> tool }
}
// endregion

fun deskByMeaning(model: ChatModel, imported: List<Tool>, likeness: suspend (String, String) -> Double): SimpleAgent = createAgent {
    this.model = model
    // region use-by-meaning
    middleware { use(toolSearchMiddleware(matcher = ByMeaning(likeness)) { addAll(imported) }) }
    // endregion
}

class ToolSearchGuideTest {
    private val imported = ToolsBuilder<Unit>().apply {
        readTool<OrderId>("track_parcel", "Says where a parcel is") { "on its way" }
        readTool<OrderId>("list_invoices", "Lists the invoices of an order") { "none" }
    }.build()

    private fun searching(query: String) = FakeModel.ofSteps(FakeStep.toolCall("search_tools", """{"query":"$query"}"""), FakeStep.reply("done"))

    private fun FakeModel.offered() = requests.map { request -> request.tools.map { it.name } }

    @Test
    fun `the desk finds an imported tool by its words`() = runBlocking {
        val model = searching("where is my parcel")
        orderDesk(model, imported).invoke("Where is my parcel?")
        assertEquals(listOf(listOf("get_order", "search_tools"), listOf("get_order", "search_tools", "track_parcel")), model.offered())
    }

    @Test
    fun `a matcher of the application decides what is found`() = runBlocking {
        val model = searching("bill")
        deskByMeaning(model, imported) { query, text -> if (query == "bill" && "invoices" in text) 0.9 else 0.1 }.invoke("Show me the bill")
        assertEquals(listOf(listOf("search_tools"), listOf("search_tools", "list_invoices")), model.offered())
    }
}
