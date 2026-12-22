@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.production

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

private val catalog = object {
    suspend fun find(sku: String): String = "in stock: $sku"
    suspend fun report(sku: String): String = "sales of $sku"
}

// region tool-timeouts
@Serializable
data class Product(val sku: String)

val agent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
    timeout = 60.seconds
    toolCallTimeout = 5.seconds
    tools {
        readTool<Product>("find_product", "Look up a product") { product -> catalog.find(product.sku) }
        readTool<Product>("sales_report", "Sales of a product this year", timeout = 30.seconds) { product ->
            catalog.report(product.sku)
        }
    }
}
// endregion
