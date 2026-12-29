@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.StructuredOutput
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.server.routing.application
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** A resolver that runs into a time limit of its own has thrown, while its request still waits for the documented 500. */
class ResolverOwnTimeoutTest {
    @Serializable
    private data class Parcel(val id: Int)

    private val model = FakeModel.scripted("""{"id":7}""")

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private suspend fun ownTimeout(): Nothing = withTimeout(1.milliseconds) { awaitCancellation() }

    private fun answersInternalError(path: String, plugin: KaitConfig.() -> Unit = {}, route: Route.() -> Unit) = testApplication {
        application {
            install(Kait) {
                agent = createAgent { model = this@ResolverOwnTimeoutTest.model }
                principalId = { call -> call.request.headers["X-User"] }
                plugin()
            }
            routing { route() }
        }
        val response = client.post(path) {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"Find parcel 7"}""")
        }
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.InternalServerError, response.status, body)
        assertTrue("\"type\":\"internal_error\"" in body, body)
        assertEquals(0, model.requests.size)
        val logged = CapturedLogs.from("dev.ryvn.kait").filter { it.level == Level.ERROR }
        assertEquals(1, logged.size, CapturedLogs.all().toString())
        assertTrue(generateSequence(logged.single().throwable) { it.cause }.any { it is TimeoutCancellationException })
    }

    @Test
    fun `a context resolver of the structured route that times out by itself answers 500`() =
        answersInternalError("/structured-output") {
            kaitStructuredOutput(
                createAgent<String> { model = this@ResolverOwnTimeoutTest.model },
                StructuredOutput(Parcel.serializer()),
                context = { ownTimeout() },
            )
        }

    @Test
    fun `a principal resolver that times out by itself answers 500`() =
        answersInternalError("/chat", plugin = { principalId = { ownTimeout() } }) { kaitAgent("/chat") }

    @Test
    fun `a tenant resolver that times out by itself answers 500`() =
        answersInternalError("/chat", plugin = { tenantOf = { ownTimeout() } }) { kaitAgent("/chat") }

    @Test
    fun `a context resolver of the typed chat routes that times out by itself answers 500`() {
        for (path in listOf("/chat", "/chat/stream")) {
            CapturedLogs.clear()
            answersInternalError(path) {
                kaitAgent(createAgent<String> { model = this@ResolverOwnTimeoutTest.model }, context = { ownTimeout() })
            }
        }
    }

    @Test
    fun `a context resolver of the run routes that times out by itself answers 500`() =
        answersInternalError("/runs/r1") {
            kaitRuns(RunRegistry(createAgent<String> { model = this@ResolverOwnTimeoutTest.model }, application), context = { ownTimeout() })
        }

    @Test
    fun `a context resolver of the turn routes that times out by itself answers 500`() =
        answersInternalError("/turns/t1") {
            kaitTurns(
                createAgent<String> {
                    model = this@ResolverOwnTimeoutTest.model
                    executionStore = InMemoryExecutionStore()
                },
                context = { ownTimeout() },
            )
        }
}
