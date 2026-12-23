package dev.ryvn.kait.examples.chat

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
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
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import java.security.MessageDigest

@Serializable
data class WeatherInput(val city: String)

private val demoUsers = mapOf("alice" to "wonderland", "bob" to "builder")

fun weatherAgent(chatModel: ChatModel): SimpleAgent = createAgent {
    model = chatModel
    systemPrompt = "You are a concise travel assistant. Use get_weather for weather questions."
    checkpointer = InMemoryCheckpointer()
    tools {
        readTool<WeatherInput>("get_weather", "Get the current weather for a city") { input ->
            "Sunny, 24 C in ${input.city}"
        }
    }
}

fun Application.chatModule(agent: SimpleAgent) {
    install(Authentication) {
        basic {
            realm = "kait-chat"
            validate { credentials ->
                demoUsers[credentials.name]
                    ?.takeIf { MessageDigest.isEqual(it.toByteArray(), credentials.password.toByteArray()) }
                    ?.let { UserIdPrincipal(credentials.name) }
            }
        }
    }
    install(Kait) {
        this.agent = agent
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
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
    println("""Try: curl -u alice:wonderland -H 'Content-Type: application/json' -d '{"message":"Weather in Taipei?"}' localhost:8080/chat""")
    embeddedServer(CIO, port = 8080) { chatModule(weatherAgent(modelFromEnvironment())) }.start(wait = true)
}
