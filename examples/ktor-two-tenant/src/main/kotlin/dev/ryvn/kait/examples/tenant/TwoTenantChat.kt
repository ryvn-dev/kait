package dev.ryvn.kait.examples.tenant

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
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

/** Who a run acts for, resolved from the authenticated request, never from the request body. */
data class TenantCaller(val tenant: String, val user: String)

/** Authenticated identity; [name] namespaces conversation history per tenant and user. */
class TenantPrincipal(val tenant: String, val user: String) {
    val name: String get() = "$tenant:$user"
}

@Serializable
data class LookupOrder(val orderId: String)

/** Tenant-scoped orders. The same order id exists in both tenants with different contents. */
class Orders {
    private val byTenant: Map<String, Map<String, String>> = mapOf(
        "acme" to mapOf(
            "order-1" to "Acme order-1: 10 keyboards, shipped",
            "order-acme-only" to "Acme order-acme-only: 1 standing desk, pending",
        ),
        "globex" to mapOf(
            "order-1" to "Globex order-1: 3 monitors, delivered",
        ),
    )

    var executedLookups: Int = 0
        private set

    fun owns(tenant: String, orderId: String): Boolean = byTenant[tenant]?.containsKey(orderId) == true

    fun lookup(tenant: String, orderId: String): String {
        executedLookups++
        return byTenant.getValue(tenant).getValue(orderId)
    }
}

fun tenantAgent(chatModel: ChatModel, orders: Orders): Agent<TenantCaller> = createAgent<TenantCaller> {
    model = chatModel
    systemPrompt = "You are a concise order assistant. Use lookup_order for order questions."
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<LookupOrder>(
            "lookup_order", "Look up one of the caller's tenant orders by id",
            allow = { input, caller ->
                if (orders.owns(caller.tenant, input.orderId)) {
                    ToolDecision.Allow
                } else {
                    ToolDecision.Deny("order ${input.orderId} was not found in your tenant")
                }
            },
        ) { input, caller -> orders.lookup(caller.tenant, input.orderId) }
    }
}

private data class DemoUser(val tenant: String, val user: String, val password: String)

private val demoUsers = listOf(
    DemoUser(tenant = "acme", user = "alice", password = "acme-alice"),
    DemoUser(tenant = "acme", user = "bob", password = "acme-bob"),
    DemoUser(tenant = "globex", user = "alice", password = "globex-alice"),
    DemoUser(tenant = "globex", user = "carol", password = "globex-carol"),
)

fun Application.twoTenantModule(agent: Agent<TenantCaller>) {
    install(Authentication) {
        basic {
            realm = "kait-two-tenant"
            validate { credentials ->
                demoUsers
                    .firstOrNull { "${it.user}@${it.tenant}" == credentials.name }
                    ?.takeIf { MessageDigest.isEqual(it.password.toByteArray(), credentials.password.toByteArray()) }
                    ?.let { TenantPrincipal(it.tenant, it.user) }
            }
        }
    }
    install(Kait) {
        agentWithContext(agent) { call ->
            val principal = call.principal<TenantPrincipal>()
                ?: error("kaitAgent route reached without a TenantPrincipal; wrap it in authenticate { }")
            TenantCaller(principal.tenant, principal.user)
        }
        principalId = { call -> call.principal<TenantPrincipal>()?.name }
    }
    routing {
        authenticate {
            kaitAgent("/chat")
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
    println(
        """
        Same conversation id, two tenants:
          curl -u alice@acme:acme-alice -H 'Content-Type: application/json' \
            -d '{"message":"Where is order-1?","conversationId":"shared"}' localhost:8080/chat
          curl -u alice@globex:globex-alice -H 'Content-Type: application/json' \
            -d '{"message":"Where is order-1?","conversationId":"shared"}' localhost:8080/chat
        """.trimIndent(),
    )
    embeddedServer(CIO, port = 8080) {
        twoTenantModule(tenantAgent(modelFromEnvironment(), Orders()))
    }.start(wait = true)
}
