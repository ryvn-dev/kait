package dev.ryvn.kait.ktor

import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLog
import dev.ryvn.kait.testlogging.CapturedLogs
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerFaultLoggingTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun errors(): List<CapturedLog> = CapturedLogs.from("dev.ryvn.kait").filter { it.level == Level.ERROR }

    private fun ApplicationTestBuilder.chat(model: FakeModel, principal: (String?) -> String? = { it }) {
        application {
            install(Kait) {
                agent = createAgent {
                    this.model = model
                    maxRetries = 0
                }
                principalId = { call -> principal(call.request.headers["X-User"]) }
                heartbeatInterval = null
            }
            routing { kaitAgent("/chat") }
        }
    }

    // Coroutines may hand the route a copy of the exception with the stack recovered, so compare type and message.
    private fun assertSameFailure(expected: Throwable, logged: Throwable?) {
        assertEquals(expected::class, logged?.let { it::class }, CapturedLogs.all().toString())
        assertEquals(expected.message, logged?.message)
    }

    private fun assertNoPayload(lines: List<CapturedLog>) {
        for (line in lines) {
            assertFalse("my private question" in line.message + line.keyValues, line.toString())
        }
    }

    @Test
    fun `a failure the routes do not map is logged at ERROR with its cause before the 500`() = testApplication {
        val failure = IllegalStateException("connection to db-internal-7 refused")
        chat(FakeModel.ofSteps(FakeStep.error(failure)))

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"my private question"}""")
        }

        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertFalse("db-internal-7" in response.bodyAsText())
        val logged = errors()
        assertEquals(1, logged.size, CapturedLogs.all().toString())
        assertSameFailure(failure, logged.single().throwable)
        assertEquals("internal_error", logged.single().keyValues["type"])
        assertNoPayload(CapturedLogs.all())
    }

    @Test
    fun `the stream route logs an unmapped failure at ERROR before its error event`() = testApplication {
        val failure = IllegalStateException("broken invariant")
        chat(FakeModel.ofSteps(FakeStep.error(failure)))

        val response = client.post("/chat/stream") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"my private question"}""")
        }

        assertTrue("\"type\":\"internal_error\"" in response.bodyAsText())
        assertSameFailure(failure, errors().single().throwable)
    }

    @Test
    fun `a principal resolver that throws is logged at ERROR`() = testApplication {
        chat(FakeModel.scripted("never")) { error("session store unreachable") }

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            setBody("""{"message":"hello"}""")
        }

        assertEquals(HttpStatusCode.InternalServerError, response.status)
        assertEquals("session store unreachable", errors().single().throwable?.message, CapturedLogs.all().toString())
    }

    @Test
    fun `a mapped failure is answered without an ERROR line`() = testApplication {
        chat(FakeModel.ofSteps(FakeStep.error(ProviderException(503, "provider down"))))

        val response = client.post("/chat") {
            contentType(ContentType.Application.Json)
            header("X-User", "alice")
            setBody("""{"message":"hello"}""")
        }

        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(emptyList(), errors())
    }
}
