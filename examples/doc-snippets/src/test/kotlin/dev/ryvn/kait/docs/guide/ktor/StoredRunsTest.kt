@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitAgent
import dev.ryvn.kait.ktor.kaitTurns
import dev.ryvn.kait.ktor.turnRunIdFor
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.auth.principal
import io.ktor.server.routing.Route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals

// region stored-turns
fun Route.storedChat(agent: SimpleAgent) {
    kaitTurns(agent, context = { }, path = "/turns")
}
// endregion

class StoredRunsTest {
    private val store = InMemoryExecutionStore()
    private val chatAgent = createAgent {
        model = FakeModel.scripted("Hello, Ann.")
        executionStore = store
    }

    @Test
    fun `kaitAgent stores no run`() = assertEquals(emptyList(), runsAfter("/chat"))

    @Test
    fun `the stream of kaitAgent stores no run`() = assertEquals(emptyList(), runsAfter("/chat/stream"))

    @Test
    fun `kaitTurns stores the run`() = assertEquals(listOf(turnRunIdFor("ann", "run-1")), runsAfter("/turns/run-1"))

    @Test
    fun `kaitTurns stores the run it streams`() =
        assertEquals(listOf(turnRunIdFor("ann", "run-1")), runsAfter("/turns/run-1/stream"))

    private fun runsAfter(path: String): List<String> {
        var runs = emptyList<String>()
        testApplication {
            application {
                install(Authentication) { basic { validate { login -> UserIdPrincipal(login.name) } } }
                install(Kait) {
                    agent = chatAgent
                    principalId = { call -> call.principal<UserIdPrincipal>()?.name }
                }
                routing {
                    authenticate {
                        kaitAgent("/chat")
                        storedChat(chatAgent)
                    }
                }
            }
            val response = client.post(path) {
                basicAuth("ann", "secret")
                contentType(ContentType.Application.Json)
                setBody("""{"message": "Hi"}""")
            }
            assertEquals(HttpStatusCode.OK, response.status)
            runs = store.listRuns(10).map { it.runId }
        }
        return runs
    }
}
