package dev.ryvn.kait.examples.tenant

import dev.ryvn.kait.ChatModel
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** One demo login. Note [acmeAlice] and [globexAlice]: same user name, different tenants. */
data class TenantUser(val username: String, val password: String) {
    companion object {
        val acmeAlice = TenantUser("alice@acme", "acme-alice")
        val acmeBob = TenantUser("bob@acme", "acme-bob")
        val globexAlice = TenantUser("alice@globex", "globex-alice")
        val globexCarol = TenantUser("carol@globex", "globex-carol")
    }
}

/**
 * Copy-and-modify test kit for a two-tenant Kait Ktor app: run the real module
 * under Ktor's test host, chat as each tenant's users over the same
 * conversation ids, and assert nothing crosses the tenant boundary.
 */
class TwoTenantTestKit(private val builder: ApplicationTestBuilder) {

    suspend fun chat(
        user: TenantUser,
        message: String,
        conversationId: String = "shared",
    ): HttpResponse = builder.client.post("/chat") {
        contentType(ContentType.Application.Json)
        basicAuth(user.username, user.password)
        setBody("""{"message":"$message","conversationId":"$conversationId"}""")
    }

    suspend fun chatText(
        user: TenantUser,
        message: String,
        conversationId: String = "shared",
    ): String {
        val response = chat(user, message, conversationId)
        assertEquals(HttpStatusCode.OK, response.status)
        return response.bodyAsText()
    }

    suspend fun assertUnauthorized(user: TenantUser, message: String = "Hi") {
        val response = chat(user, message)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    fun assertSees(body: String, expected: String) {
        assertTrue(body.contains(expected), "expected to see '$expected' in: $body")
    }

    fun assertDoesNotSee(body: String, secret: String) {
        assertFalse(body.contains(secret), "must not leak '$secret' into: $body")
    }
}

/** Runs [block] against the two-tenant module with [model] and a fresh [Orders]. */
fun twoTenantTest(
    model: ChatModel,
    orders: Orders = Orders(),
    block: suspend TwoTenantTestKit.() -> Unit,
) = testApplication {
    application { twoTenantModule(tenantAgent(model, orders)) }
    TwoTenantTestKit(this).block()
}
