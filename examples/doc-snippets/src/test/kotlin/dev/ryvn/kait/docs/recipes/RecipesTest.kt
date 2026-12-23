@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.recipes

import com.sun.net.httpserver.HttpServer
import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.Usage
import dev.ryvn.kait.docs.recipes.approval.answer
import dev.ryvn.kait.docs.recipes.budget.researchAgent
import dev.ryvn.kait.docs.recipes.chat.chat
import dev.ryvn.kait.docs.recipes.documents.User
import dev.ryvn.kait.docs.recipes.documents.documentAgent
import dev.ryvn.kait.docs.recipes.documents.leaseIndex
import dev.ryvn.kait.docs.recipes.ollama.localAgent
import dev.ryvn.kait.docs.recipes.retry.stockAgent
import dev.ryvn.kait.docs.recipes.typed.Contact
import dev.ryvn.kait.docs.recipes.typed.contactIn
import dev.ryvn.kait.rag.sources
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Runs the programs of `docs/recipes/` with a scripted model. */
class RecipesTest {
    /** What the model read from its one tool call. */
    private fun FakeModel.toolAnswer(): String = requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text

    @Test
    fun `retry - the third call answers, and the model hears of no failure`() = runTest {
        var calls = 0
        val model = FakeModel.ofSteps(FakeStep.toolCall("check_stock", """{"sku":"lamp-7"}"""), FakeStep.reply("We have 12."))

        val text = stockAgent(model) { if (++calls < 3) throw IOException("down") else 12 }.invoke("How many?").text

        assertEquals("We have 12.", text)
        assertEquals(3, calls)
        assertEquals("12 in stock", model.toolAnswer())
    }

    @Test
    fun `approval - an approved call runs, a rejected one does not`() = runTest {
        val asked = mutableListOf<String>()
        suspend fun toolResult(approve: Boolean): String {
            val model = FakeModel.ofSteps(FakeStep.toolCall("refund", """{"order":"order-1","cents":6000}"""), FakeStep.reply("Done."))
            assertEquals("Done.", answer(model, "Refund it") { toolCall -> asked.add(toolCall); approve })
            return model.toolAnswer()
        }

        assertEquals("refunded 6000 of order-1 (refund:order-1:6000)", toolResult(approve = true))
        assertTrue("Not this one." in toolResult(approve = false))
        assertEquals(List(2) { """refund {"order":"order-1","cents":6000}""" }, asked)
    }

    @Test
    fun `typed answer - the reply comes back as a data class`() = runTest {
        val model = FakeModel.scripted("""{"name":"Ada","company":"Lovelace Ltd","email":null}""")

        assertEquals(Contact("Ada", "Lovelace Ltd", null), contactIn("Hi, Ada here", model))
    }

    @Test
    fun `chat endpoint - a conversation is remembered for its user only`() = testApplication {
        val model = FakeModel.scripted("Hello, Ada.", "You are Ada.", "I do not know.")
        application { chat(model, mapOf("token-of-ada" to "ada", "token-of-bob" to "bob")::get) }
        suspend fun HttpClient.say(message: String, token: String) = post("/chat") {
            bearerAuth(token)
            contentType(ContentType.Application.Json)
            setBody("""{"message": "$message", "conversationId": "c1"}""")
        }.status

        assertEquals(HttpStatusCode.OK, client.say("My name is Ada.", "token-of-ada"))
        assertEquals(HttpStatusCode.OK, client.say("What is my name?", "token-of-ada"))
        assertEquals(HttpStatusCode.OK, client.say("What is my name?", "token-of-bob"))
        assertEquals(HttpStatusCode.Unauthorized, client.say("What is my name?", "a-guess"))

        val adaIsKnown = model.requests.map { request -> request.messages.any { it is Message.User && it.text == "My name is Ada." } }
        assertEquals(listOf(true, true, false), adaIsKnown)
    }

    @Test
    fun `local model - the request goes to the local server, with no key`() = runBlocking {
        val seen = mutableListOf<String?>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            seen += exchange.requestHeaders.getFirst("Authorization")
            seen += exchange.requestBody.readBytes().decodeToString()
            val reply = """{"choices":[{"message":{"role":"assistant","content":"It can pause."},"finish_reason":"stop"}],"usage":{"prompt_tokens":1,"completion_tokens":1}}"""
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, reply.length.toLong())
            exchange.responseBody.use { it.write(reply.toByteArray()) }
        }
        server.start()
        try {
            val agent = localAgent("http://localhost:${server.address.port}/v1")

            assertEquals("It can pause.", agent.invoke("What is a coroutine?").text)
        } finally {
            server.stop(0)
        }
        assertEquals(null, seen[0], "the Authorization header")
        assertTrue("\"llama3.2\"" in seen[1].orEmpty())
    }

    @Test
    fun `cost cap - no further model call once the budget is spent`() = runTest {
        val model = FakeModel.ofSteps(
            (FakeStep.toolCall("look_up", """{"words":"lamps"}""") as FakeStep.ToolCallStep).withUsage(Usage(inputTokens = 400_000, outputTokens = 0)),
            FakeStep.reply("Never asked for."),
        )

        assertFailsWith<BudgetExceededException> { researchAgent(model).invoke("What do we know about lamps?") }
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `documents - the answer comes with the page it was found on, for its tenant only`() = runTest {
        suspend fun sourcesFor(tenant: String): List<String> {
            val model = FakeModel.ofSteps(FakeStep.toolCall("search", """{"query":"notice lease"}"""), FakeStep.reply("Three months."))
            val result = documentAgent(model, leaseIndex()).invoke("How much notice?", context = User(tenant))
            return result.sources().map { "${it.documentId}, ${it.locator}" }
        }

        assertEquals(listOf("lease-7, page 2"), sourcesFor("acme"))
        assertEquals(emptyList(), sourcesFor("another"))
    }
}
