@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.manifest
import dev.ryvn.kait.test.FakeModel
import kotlin.test.Test
import kotlin.test.assertContains

class OrderToolsTest {
    private val orders = object : OrderBook {
        override suspend fun find(id: String, customer: String): String? = null

        override suspend fun cancel(id: String, customer: String, key: String): String = "cancelled"
    }

    // region order-tools-card
    @Test
    fun `the order tools keep their contract`() {
        val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
        val card = orderToolsContract().card(tools)
        assertContains(card, "cancel_order: write")
    }
    // endregion

    // region order-tools-limit
    @Test
    fun `the card of an agent's order tools names their limit`() {
        val agent = createAgent<Customer> {
            model = FakeModel.scripted("unused")
            middleware { use(toolCallLimitMiddleware("cancel_order", 3)) }
            tools { orderTools(orders) }
        }
        val tools = ToolsBuilder<Customer>().apply { orderTools(orders) }.build()
        val card = orderToolsContract().card(tools, agent.manifest())
        assertContains(card, "Call limit: 3 of this tool in one turn (toolCalls:cancel_order#1)")
    }
    // endregion
}
