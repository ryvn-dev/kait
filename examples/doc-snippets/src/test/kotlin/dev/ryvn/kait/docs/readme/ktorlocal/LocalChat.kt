package dev.ryvn.kait.docs.readme.ktorlocal

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.openai.openAi
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing

fun main() {
    embeddedServer(CIO, port = 8080) {
        install(Kait) {
            agent = createAgent {
                model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"))
                checkpointer = InMemoryCheckpointer()
            }
            allowAnonymous = true
        }
        routing {
            kaitAgent("/chat")
        }
    }.start(wait = true)
}
