package dev.ryvn.kait.docs.guide.ktor

import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

fun Application.chat(chatAgent: SimpleAgent) {
    install(Authentication) {
        basic {
            validate { login -> if (login.password == "secret") UserIdPrincipal(login.name) else null }
        }
    }
    install(Kait) {
        agent = chatAgent
        principalId = { call -> call.principal<UserIdPrincipal>()?.name }
    }
    routing {
        authenticate { kaitAgent("/chat") }
    }
}

class ChatRouteTest {
    private val fake = FakeModel.scripted("Hello, Ann.")
    private val chatAgent = createAgent { model = fake }

    @Test
    fun `a signed-in user gets the answer`() = testApplication {
        application { chat(chatAgent) }

        val response = client.post("/chat") {
            basicAuth("ann", "secret")
            contentType(ContentType.Application.Json)
            setBody("""{"message": "Hi"}""")
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("Hello, Ann.", body.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `without a login the model is not asked`() = testApplication {
        application { chat(chatAgent) }

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message": "Hi"}""")
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(0, fake.requests.size)
    }
}
