@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.llms

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.ChatRequest
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.conversationIdFor
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.ktor.kaitHttpError
import dev.ryvn.kait.middleware.GuardrailResult
import dev.ryvn.kait.middleware.inputGuardrailMiddleware
import dev.ryvn.kait.middleware.toolOutputLimitMiddleware
import dev.ryvn.kait.middleware.toolTimeoutMiddleware
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val weatherService = object {
    fun current(city: String): String = "Sunny in $city"
}

private val accounts = object {
    fun find(accountId: String, tenantId: String): String = "account $accountId in $tenantId"
}

@Serializable
data class AccountInput(val accountId: String)

@Serializable
data class Ticket(val category: String, val urgent: Boolean)

// region weather-input
@Serializable
data class WeatherInput(val city: String)
// endregion

fun weatherAgent(): SimpleAgent {
    // region weather-agent
    val agent = createAgent {
        model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
        tools {
            readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
                weatherService.current(input.city)
            }
        }
    }
    // endregion
    return agent
}

fun boundedAgent(): SimpleAgent = createAgent {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
    // region middleware
    middleware {
        use(budgetMiddleware(maxTokens = 50_000))
        use(inputGuardrailMiddleware("no-credentials") { text ->
            if ("password" in text.lowercase()) GuardrailResult.Tripwire("message contains a credential")
            else GuardrailResult.Pass
        })
        use(toolTimeoutMiddleware(10.seconds))
        use(toolOutputLimitMiddleware(maxChars = 8_000))
    }
    // endregion
}

// region request-context
data class RequestContext(val userId: String, val tenantId: String)
// endregion

suspend fun accountAnswer(message: String, sessionId: String, userId: String, tenantId: String): String {
    // region context-agent
    val agent = createAgent<RequestContext> {
        model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
        checkpointer = InMemoryCheckpointer()
        tools {
            readTool<AccountInput>("lookup_account", "Look up an account") { input, context ->
                accounts.find(input.accountId, tenantId = context.tenantId)
            }
        }
    }

    val result = agent.invoke(message, RequestContext(userId, tenantId), conversationId = sessionId)
    // endregion
    return result.text
}

// region sentiment-type
@Serializable
data class Sentiment(val label: String, val score: Double)
// endregion

suspend fun classify(agent: SimpleAgent): Sentiment {
    // region sentiment-invoke
    val sentiment = agent.invoke<Sentiment>("Classify: 'Kotlin makes me happy'")
    // endregion
    return sentiment
}

fun Application.chat() {
    // region ktor
    install(Kait) {
        agent = createAgent {
            model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
            systemPrompt = "You are a helpful assistant."
            checkpointer = InMemoryCheckpointer()
        }
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate {
            kaitAgent("/chat")
        }
    }
    // endregion
}

fun Route.classifyTicket(agent: SimpleAgent) {
    // region own-route
    post("/support/classify") {
        val user = call.principal<UserIdPrincipal>()?.name
            ?: return@post call.respond(HttpStatusCode.Unauthorized)
        val request = Json.decodeFromString<ChatRequest>(call.receiveText())
        try {
            val ticket = agent.invoke<Ticket>(
                request.message,
                conversationIdFor(user, request.conversationId),
            )
            call.respondText(Json.encodeToString(ticket), ContentType.Application.Json)
        } catch (e: KaitException) {
            val (status, body) = kaitHttpError(e)
            call.respondText(Json.encodeToString(body), ContentType.Application.Json, status)
        }
    }
    // endregion
}

suspend fun scriptedWeather() {
    // region testing
    val agent = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("It is sunny in Taipei."),
        )
        tools { readTool<WeatherInput>("get_weather", "Get weather") { "Sunny" } }
    }
    assertEquals("It is sunny in Taipei.", agent.invoke("Weather?").text)
    // endregion
}
