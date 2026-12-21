package dev.ryvn.kait.docs.readme.ktor

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing

fun Application.module() {
    // install(Authentication) { ... } — your existing auth, unchanged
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
}

fun main() {
    embeddedServer(CIO, port = 8080, module = Application::module).start(wait = true)
}
