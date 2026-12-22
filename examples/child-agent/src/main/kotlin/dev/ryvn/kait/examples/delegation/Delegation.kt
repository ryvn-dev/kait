@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.delegation

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

/** The signed-in customer a request is for. */
class Customer(val id: String)

@Serializable
data class Reservation(val item: String)

/** Stand-in for a stock system: it only notes what was reserved, and under which key. */
class Stock {
    val reservations = CopyOnWriteArrayList<String>()

    fun reserve(item: String, key: String): String {
        reservations += "$item ($key)"
        return "$item is reserved"
    }
}

/** The warehouse agent: its own model and its own tools, one of which writes. */
fun warehouseAgent(store: RunLeases, stock: Stock, model: ChatModel): Agent<Customer> = createAgent<Customer> {
    this.model = model
    executionStore = store
    systemPrompt = "You handle stock. Reserve what you are asked for and say what you did."
    tools {
        writeTool<Reservation>(
            "reserve_item",
            "Reserves one item.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { reservation, customer -> "reserve:${customer.id}:${reservation.item}" },
        ) { reservation, _, key -> stock.reserve(reservation.item, key) }
    }
}

/** The shop agent, which hands stock work to [warehouse] as one tool call. */
// region parent
fun shopAgent(store: RunLeases, warehouse: Agent<Customer>, model: ChatModel): Agent<Customer> = createAgent<Customer> {
    this.model = model
    executionStore = store
    childAgent("warehouse", warehouse, "Reserves items in stock. Say which item.") { message, _ ->
        if (message.length <= 500) ToolDecision.Allow else ToolDecision.Deny("Ask for one item in a sentence.")
    }
}
// endregion

/** What the warehouse's model answers: it reserves the lamp, then says so once [credentialsWork] tells it can answer. */
fun warehouseModel(credentialsWork: () -> Boolean): ChatModel = FakeModel { request ->
    val done = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
    when {
        done == null -> call("reserve_item", "item", "lamp")
        !credentialsWork() -> throw ProviderException(401, "the API key expired")
        else -> ModelResponse(Message.Assistant("Done: ${done.text}."))
    }
}

/** What the shop's model answers: it delegates, then passes on what it heard. */
fun shopModel(): ChatModel = FakeModel { request ->
    val heard = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
    if (heard == null) call("warehouse", "message", "Reserve a lamp.") else ModelResponse(Message.Assistant("The warehouse says: ${heard.text}"))
}

private fun call(tool: String, field: String, value: String): ModelResponse = ModelResponse(
    Message.Assistant("", listOf(ToolCall("call-$tool", tool, buildJsonObject { put(field, value) }))),
    finishReason = FinishReason.ToolCalls,
)

/** Starts order 42, loses the API key after the reservation, and resumes with a new key; [say] gets what happened. */
suspend fun reserveAcrossAnExpiredKey(store: RunLeases, stock: Stock, say: (String) -> Unit): Turn {
    var keyWorks = false
    // New agents over the same store each time, as two processes would build them.
    val shop = { shopAgent(store, warehouseAgent(store, stock, warehouseModel { keyWorks }), shopModel()) }
    val customer = Customer("ann")
    // region resume
    val owner = TurnOwner(principal = customer.id, tenant = "acme") // from your authenticated session
    val turn = try {
        shop().start("Please reserve a lamp.", customer, runId = "order-42", owner = owner)
    } catch (e: ProviderException) {
        say("stopped: ${e.code}, status ${e.statusCode}; reserved so far: ${stock.reservations}")
        keyWorks = true // the key was replaced
        shop().resume("order-42", customer, owner)
    }
    // endregion
    say("answer: ${(turn as Turn.Completed).result.text}")
    say("reserved: ${stock.reservations}")
    say("model requests: ${turn.result.providerAttempts}")
    return turn
}

suspend fun main() {
    reserveAcrossAnExpiredKey(InMemoryExecutionStore(), Stock(), ::println)
}
