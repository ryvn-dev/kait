@file:OptIn(dev.ryvn.kait.ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.planexecute

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.withBudget
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@Serializable
data class Plan(val steps: List<String>)

@Serializable
data class StepOutcome(val done: Boolean, val summary: String)

@Serializable
data class StockQuery(val item: String)

@Serializable
data class Order(val item: String, val quantity: Int)

data class Shopper(val restockId: String, val canOrder: Boolean, val maxQuantity: Int)

data class StepResult(val step: String, val outcome: StepOutcome)

data class PlanResult(
    val completed: Boolean,
    val steps: List<StepResult>,
    val replans: Int,
    val usage: Usage,
)

class Store(stock: Map<String, Int>) {
    private val stock = ConcurrentHashMap(stock)
    private val placedKeys = ConcurrentHashMap.newKeySet<String>()
    val orders = CopyOnWriteArrayList<Order>()

    fun unitsOf(item: String): Int = stock[item] ?: 0

    fun placeOnce(order: Order, idempotencyKey: String) {
        if (!placedKeys.add(idempotencyKey)) return
        orders += order
        stock.merge(order.item, order.quantity, Int::plus)
    }
}

fun planner(model: ChatModel): Agent<Shopper> = createAgent<Shopper> {
    this.model = model
    timeout = null
    systemPrompt = "Split the goal into at most five short steps. " +
        "Each step is one instruction for an assistant that can check stock and place orders."
}

fun executor(model: ChatModel, store: Store): Agent<Shopper> = createAgent<Shopper> {
    this.model = model
    timeout = null
    systemPrompt = "Carry out exactly one step. Check stock before you order. " +
        "Report done = false with the reason if the step could not be completed."
    tools {
        readTool<StockQuery>("check_stock", "Units in stock for an item") { query ->
            "${store.unitsOf(query.item)} units of ${query.item} in stock"
        }
        writeTool<Order>(
            "place_order",
            "Order more units of an item",
            allow = { order, shopper ->
                when {
                    !shopper.canOrder -> ToolDecision.Deny("this shopper may not place orders")
                    order.quantity !in 1..shopper.maxQuantity ->
                        ToolDecision.Deny("quantity must be between 1 and ${shopper.maxQuantity}")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { order, shopper -> "${shopper.restockId}:${order.item}:${order.quantity}" },
        ) { order, _, key ->
            store.placeOnce(order, key)
            "ordered ${order.quantity} ${order.item}"
        }
    }
}

private val atMostFiveSteps: (Plan) -> String? = { plan ->
    if (plan.steps.size <= 5) null else "use at most five steps"
}

suspend fun planAndExecute(
    planner: Agent<Shopper>,
    executor: Agent<Shopper>,
    goal: String,
    shopper: Shopper,
    maxReplans: Int = 1,
    maxTokens: Int = 50_000,
    timeout: Duration = 120.seconds,
): PlanResult = executor.runScope(shopper) {
    withDeadline(timeout) {
        withBudget(maxTokens = maxTokens) {
            val results = mutableListOf<StepResult>()
            var replans = 0
            val plan = planner.invokeStructured<Plan>("Goal: $goal", context = shopper, validator = atMostFiveSteps)
            var usage = plan.usage
            var pending = plan.value.steps
            while (pending.isNotEmpty()) {
                val step = pending.first()
                pending = pending.drop(1)
                val outcome = executor.invokeStructured<StepOutcome>(step, context = shopper)
                usage += outcome.usage
                results += StepResult(step, outcome.value)
                if (outcome.value.done) continue
                if (replans == maxReplans) return@withBudget PlanResult(false, results, replans, usage)
                replans++
                val history = results.joinToString("\n") { "- ${it.step}: ${it.outcome.summary}" }
                val revised = planner.invokeStructured<Plan>(
                    "Goal: $goal\nSo far:\n$history\nThe last step failed. Plan only the remaining steps.",
                    context = shopper,
                    validator = atMostFiveSteps,
                )
                usage += revised.usage
                pending = revised.value.steps
            }
            PlanResult(true, results, replans, usage)
        }
    }
}

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel whose first order is denied.")
    return FakeModel.ofSteps(
        FakeStep.reply("""{"steps":["Order 50 chicken","Check rice stock"]}"""),
        FakeStep.toolCall("place_order", buildJsonObject { put("item", "chicken"); put("quantity", 50) }),
        FakeStep.reply("""{"done":false,"summary":"The order was denied: quantity must be between 1 and 20."}"""),
        FakeStep.reply("""{"steps":["Order 20 chicken","Check rice stock"]}"""),
        FakeStep.toolCall("place_order", buildJsonObject { put("item", "chicken"); put("quantity", 20) }),
        FakeStep.reply("""{"done":true,"summary":"Ordered 20 chicken."}"""),
        FakeStep.toolCall("check_stock", buildJsonObject { put("item", "rice") }),
        FakeStep.reply("""{"done":true,"summary":"40 units of rice in stock."}"""),
    )
}

suspend fun main() {
    val model = modelFromEnvironment()
    val store = Store(mapOf("chicken" to 2, "rice" to 40))
    val result = planAndExecute(
        planner(model),
        executor(model, store),
        goal = "Make sure the kitchen has at least 20 chicken and 20 rice for Friday.",
        shopper = Shopper(restockId = "restock-friday", canOrder = true, maxQuantity = 20),
    )
    result.steps.forEach { println("${if (it.outcome.done) "done" else "failed"}: ${it.step} -> ${it.outcome.summary}") }
    println("completed: ${result.completed}, replans: ${result.replans}, tokens: ${result.usage.totalTokens}")
    println("orders: ${store.orders}")
}
