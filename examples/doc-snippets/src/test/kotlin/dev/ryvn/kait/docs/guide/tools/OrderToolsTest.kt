@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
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
}
