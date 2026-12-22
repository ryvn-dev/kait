@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunRegistry
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** User 42 exists in two tenants; neither may see the other's conversation, run or turn. */
class TenantScopingTest {
    private val seen = CopyOnWriteArrayList<ModelRequest>()
    private val model = FakeModel { request ->
        seen += request
        ModelResponse(Message.Assistant("ok"), Usage(1, 1), FinishReason.Stop)
    }
    private val checkpointer = InMemoryCheckpointer()
    private val store = InMemoryExecutionStore()
    private lateinit var registry: RunRegistry<Unit>

    private fun ApplicationTestBuilder.app(tenants: Boolean = true) {
        application {
            registry = RunRegistry(createAgent<Unit> { this.model = this@TenantScopingTest.model }, this)
            install(Kait) {
                principalId = { call -> call.request.headers["X-User"] }
                if (tenants) tenantOf = { call -> call.request.headers["X-Tenant"] }
                heartbeatInterval = null
            }
            routing {
                kaitAgent(createAgent { this.model = this@TenantScopingTest.model; checkpointer = this@TenantScopingTest.checkpointer }, "/chat")
                kaitRuns(registry, context = { })
                kaitTurns(
                    createAgent<Unit> {
                        this.model = this@TenantScopingTest.model
                        checkpointer = this@TenantScopingTest.checkpointer
                        executionStore = store
                    },
                    context = { },
                )
            }
        }
    }

    private suspend fun HttpClient.send(path: String, tenant: String?, body: String): HttpResponse = post(path) {
        header("X-User", "42")
        tenant?.let { header("X-Tenant", it) }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun lastRequestText(): String = seen.last().messages.joinToString("\n") { it.toString() }

    @Test
    fun `the chat route keeps the same conversation id of the same principal apart in two tenants`() = testApplication {
        app()

        assertEquals(HttpStatusCode.OK, client.send("/chat", "acme", """{"message":"acme-secret","conversationId":"c1"}""").status)
        assertEquals(HttpStatusCode.OK, client.send("/chat", "globex", """{"message":"hello","conversationId":"c1"}""").status)

        assertFalse("acme-secret" in lastRequestText(), lastRequestText())
    }

    @Test
    fun `the run route keeps the same run id of the same principal apart in two tenants`() = testApplication {
        app()

        val acme = client.send("/runs/r1", "acme", """{"message":"acme run"}""")
        val globex = client.send("/runs/r1", "globex", """{"message":"globex run"}""")

        assertEquals(HttpStatusCode.Accepted, acme.status, acme.bodyAsText())
        assertEquals(HttpStatusCode.Accepted, globex.status, globex.bodyAsText())
    }

    @Test
    fun `the turn route keeps the same conversation id of the same principal apart in two tenants`() = testApplication {
        app()

        val acme = client.send("/turns/t1", "acme", """{"message":"acme-secret","conversationId":"c1"}""")
        val globex = client.send("/turns/t2", "globex", """{"message":"hello","conversationId":"c1"}""")

        assertEquals(HttpStatusCode.OK, acme.status, acme.bodyAsText())
        assertEquals(HttpStatusCode.OK, globex.status, globex.bodyAsText())
        assertFalse("acme-secret" in lastRequestText(), lastRequestText())
    }

    @Test
    fun `the same principal starts the same run id as its own turn in each tenant`() = testApplication {
        app()

        val acme = client.send("/turns/t1", "acme", """{"message":"first"}""")
        val globex = client.send("/turns/t1", "globex", """{"message":"second"}""")

        assertEquals("completed", Json.parseToJsonElement(acme.bodyAsText()).jsonObject.getValue("status").jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, globex.status, globex.bodyAsText())
        assertEquals("completed", Json.parseToJsonElement(globex.bodyAsText()).jsonObject.getValue("status").jsonPrimitive.content)
    }

    @Test
    fun `the tenant overloads name the ids the routes use`() = testApplication {
        app()

        client.send("/chat", "acme", """{"message":"acme chat","conversationId":"c1"}""")
        client.send("/runs/r1", "acme", """{"message":"acme run"}""")

        val acmeChat = checkpointer.load(conversationIdFor("42", "c1", "acme")!!)
        assertTrue(acmeChat.any { "acme chat" in it.toString() }, acmeChat.toString())
        assertTrue(checkpointer.load(conversationIdFor("42", "c1", "globex")!!).isEmpty())
        assertTrue(checkpointer.load(conversationIdFor("42", "c1")!!).isEmpty())
        assertNotNull(registry.observe(runIdFor("42", "r1", "acme"), 0))
        assertNull(registry.observe(runIdFor("42", "r1", "globex"), 0))
        assertNull(registry.observe(runIdFor("42", "r1"), 0))
        assertEquals(null, conversationIdFor("42", " ", "acme"))
        assertFailsWith<IllegalArgumentException> { runIdFor("42", "r1", " ") }
        assertFailsWith<IllegalArgumentException> { conversationIdFor("42", "c1", "") }
    }

    @Test
    fun `the scoped-id codec reads back the tenant of every id it builds and of no other`() {
        val ids = listOf(ScopedIds.ofPrincipal("42", "r1"), ScopedIds.ofAnonymous("r1"), ScopedIds.ofPrincipal("kait:t4:acme", "x"))
        for (id in ids) {
            assertTrue(ScopedIds.inTenantOf(id, null), id)
            for (tenant in listOf("acme", "kait-ktor", "a:b", "acm")) {
                val scoped = ScopedIds.inTenant(tenant, id)
                assertTrue(ScopedIds.inTenantOf(scoped, tenant), scoped)
                assertFalse(ScopedIds.inTenantOf(scoped, null), scoped)
                assertFalse(ScopedIds.inTenantOf(scoped, tenant + "x"), scoped)
            }
        }
        for (principal in listOf("42", "a:b", "kait:t4:acme", "clerk-ann@acme.example")) {
            val id = ScopedIds.ofPrincipal(principal, "r:1")
            assertEquals(principal, ScopedIds.principalOf(id))
            assertEquals(principal, ScopedIds.principalOf(ScopedIds.inTenant("ac:me", id)))
        }
        for (other in listOf(ScopedIds.ofAnonymous("r1"), "r1", "kait:", "kait:9:ann:r1", "kait:0::r1", "kait:t4:acme:r1", "kait:tx:acme:id")) {
            assertEquals(null, ScopedIds.principalOf(other), other)
        }
        for (malformed in listOf("kait:t", "kait:tx:acme:id", "kait:t0::id", "kait:t9:acme:id", "kait:t4:acmeid")) {
            assertFalse(ScopedIds.inTenantOf(malformed, "acme"), malformed)
            assertFalse(ScopedIds.inTenantOf(malformed, null), malformed)
        }
    }

    @Test
    fun `a tenant named kait-ktor does not share turns made before tenantOf was set`() {
        testApplication {
            app(tenants = false)
            assertEquals(HttpStatusCode.OK, client.send("/turns/t1", null, """{"message":"before tenants"}""").status)
        }
        val calls = seen.size
        testApplication {
            app(tenants = true)
            val again = client.send("/turns/t1", "kait-ktor", """{"message":"after tenants"}""")
            assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
            assertTrue(seen.size > calls, "the tenant's turn did not run: it was answered from the earlier one")
        }
    }
}
