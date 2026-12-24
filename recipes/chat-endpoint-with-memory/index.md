# A chat endpoint with Ktor that remembers the conversation

> Kait 0.3.0-alpha.1. All pages: https://ryvn-dev.github.io/kait/llms.txt

Serve an agent over HTTP with `kait-ktor`. A `checkpointer` keeps the history, and each signed-in user has conversations of
their own.

```kotlin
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
```

Beside `kait`, the build needs these, in the versions of [the Ktor guide](https://ryvn-dev.github.io/kait/guide/ktor/index.md#dependencies):
`io.github.ryvn-dev:kait-ktor`, `io.ktor:ktor-server-cio` and `io.ktor:ktor-server-auth`. Send two messages with the same
`conversationId`:

```bash
curl -s http://localhost:8080/chat -H 'Authorization: Bearer token-of-ada' \
  -H 'Content-Type: application/json' -d '{"message": "My name is Ada.", "conversationId": "c1"}'
curl -s http://localhost:8080/chat -H 'Authorization: Bearer token-of-ada' \
  -H 'Content-Type: application/json' -d '{"message": "What is my name?", "conversationId": "c1"}'
```

- `/chat/stream` takes the same request and answers with server-sent events.
- The same `conversationId` from another user is another conversation.
- `InMemoryCheckpointer` keeps the last 100 messages of a conversation and loses them all when the process ends. To keep
  them, use [a store over JDBC](https://ryvn-dev.github.io/kait/stores/index.md#use-it-with-an-agent) (experimental).

The full pages are [Ktor](https://ryvn-dev.github.io/kait/guide/ktor/index.md) and [Memory](https://ryvn-dev.github.io/kait/guide/memory/index.md).
