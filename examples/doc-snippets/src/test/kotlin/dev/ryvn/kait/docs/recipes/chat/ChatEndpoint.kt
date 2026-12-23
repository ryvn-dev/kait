package dev.ryvn.kait.docs.recipes.chat

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing

fun Application.chat(model: ChatModel, userOf: (token: String) -> String?) {
    install(Authentication) {
        bearer { authenticate { login -> userOf(login.token)?.let(::UserIdPrincipal) } }
    }
    install(Kait) {
        agent = createAgent(model) {
            systemPrompt = "You are a helpful assistant."
            checkpointer = InMemoryCheckpointer()
        }
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate { kaitAgent("/chat") }
    }
}

fun main() {
    // Stands for your own login.
    val users = mapOf("token-of-ada" to "ada", "token-of-bob" to "bob")
    val model = openAi("gpt-6-luna")
    embeddedServer(CIO, port = 8080) { chat(model, users::get) }.start(wait = true)
}
