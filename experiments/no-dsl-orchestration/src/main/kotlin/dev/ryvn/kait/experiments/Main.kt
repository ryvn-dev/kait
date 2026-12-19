package dev.ryvn.kait.experiments

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class SalesQuery(val storeId: String)

@Serializable
data class StockQuery(val sku: String)

data class SalesFinding(val summary: String, val anomalySku: String?)
data class StockFinding(val summary: String)
data class Report(val sales: SalesFinding, val stock: StockFinding?, val staffing: String)

suspend fun analyzeSales(storeId: String): SalesFinding {
    val agent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("sales", buildJsonObject { put("storeId", storeId) }),
            FakeStep.reply("sales anomaly in sku-7"),
        )
        tools {
            readTool<SalesQuery>("sales", "Read sales for a store") { query ->
                "store=${query.storeId} revenue=1200 anomaly=sku-7"
            }
        }
    }
    val text = agent.invoke("Analyze sales for $storeId").text
    return SalesFinding(text, if ("sku-7" in text) "sku-7" else null)
}

suspend fun analyzeStock(sku: String): StockFinding {
    val agent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("stock", buildJsonObject { put("sku", sku) }),
            FakeStep.reply("stock covers two days"),
        )
        tools {
            readTool<StockQuery>("stock", "Read stock for a sku") { query ->
                "sku=${query.sku} onHand=14"
            }
        }
    }
    return StockFinding(agent.invoke("Analyze stock for $sku").text)
}

suspend fun analyzeStaffing(storeId: String): String {
    val agent = createAgent {
        model = FakeModel.scripted("staffing is adequate")
    }
    val events = agent.stream("Analyze staffing for $storeId").toList()
    return events.filterIsInstance<AgentEvent.Completed>().single().text
}

suspend fun analyzeRestaurant(storeId: String): Report = coroutineScope {
    val sales = async { analyzeSales(storeId) }
    val staffing = async { analyzeStaffing(storeId) }
    val salesFinding = sales.await()
    val stock = salesFinding.anomalySku?.let { sku -> async { analyzeStock(sku) } }
    Report(salesFinding, stock?.await(), staffing.await())
}

fun main() = runBlocking {
    val report = withTimeout(10_000) { analyzeRestaurant("store-1") }
    println(report)
    check(report.stock != null)
}
