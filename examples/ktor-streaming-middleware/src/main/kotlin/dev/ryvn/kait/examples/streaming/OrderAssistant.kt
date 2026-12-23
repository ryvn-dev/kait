package dev.ryvn.kait.examples.streaming

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

data class Caller(val userId: String, val isAdmin: Boolean)

@Serializable
data class OrderInput(val orderId: String)

class OrderStore {
    private val statuses = ConcurrentHashMap(mapOf("A-1001" to "shipped", "A-1002" to "processing"))

    fun status(orderId: String): String = statuses[orderId] ?: throw IllegalArgumentException("No order $orderId")

    fun ensureCancelled(orderId: String): String {
        status(orderId)
        statuses[orderId] = "cancelled"
        return "Order $orderId cancelled"
    }
}

private val demoPasswords = mapOf("alice" to "wonderland", "bob" to "builder")
private val admins = setOf("alice")

fun orderAgent(chatModel: ChatModel, orders: OrderStore): Agent<Caller> = createAgent<Caller> {
    model = chatModel
    systemPrompt = "You help customers with orders. Look an order up before answering. Cancel only when asked."
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<OrderInput>("lookup_order", "Get the status of an order") { input, _ ->
            "Order ${input.orderId} is ${orders.status(input.orderId)}"
        }
        writeTool<OrderInput>(
            "cancel_order",
            "Cancel an order",
            allow = { _, caller ->
                if (caller.isAdmin) ToolDecision.Allow else ToolDecision.Deny("only admins can cancel orders")
            },
            repeat = WriteRepeat.NewWrite,
        ) { input, _, _ -> orders.ensureCancelled(input.orderId) }
    }
    middleware {
        use(budgetMiddleware(maxTokens = 20_000))
        use(toolTimeoutMiddleware(5.seconds))
    }
}

fun Application.orderModule(agent: Agent<Caller>) {
    install(Authentication) {
        basic {
            realm = "orders"
            validate { credentials ->
                demoPasswords[credentials.name]
                    ?.takeIf { MessageDigest.isEqual(it.toByteArray(), credentials.password.toByteArray()) }
                    ?.let { Caller(credentials.name, isAdmin = credentials.name in admins) }
            }
        }
    }
    install(Kait) {
        agentWithContext(agent) { call -> call.principal<Caller>()!! }
        principalId = { call -> call.principal<Caller>()?.userId }
    }
    routing {
        authenticate {
            kaitAgent("/assistant")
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
    println("OPENAI_API_KEY is not set: answering with an offline echo model.")
    return FakeModel { request ->
        val question = request.messages.filterIsInstance<Message.User>().last().text
        ModelResponse(Message.Assistant("Offline echo: $question"))
    }
}

fun main() {
    println("""Try: curl -N -u bob:builder -H 'Content-Type: application/json' -d '{"message":"Cancel order A-1001"}' localhost:8080/assistant/stream""")
    embeddedServer(CIO, port = 8080) { orderModule(orderAgent(modelFromEnvironment(), OrderStore())) }.start(wait = true)
}
