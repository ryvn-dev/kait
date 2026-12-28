@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.oldresults

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.oldToolResultsMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
class Topic(val words: String)

@Serializable
class Refund(val orderId: String)

private object Handbook {
    fun search(words: String) = "Everything on $words. ".repeat(50)
}

private object Payments {
    fun refund(orderId: String, key: String) = "Refunded order $orderId ($key). ".repeat(20)
}

private val handbook = Handbook
private val payments = Payments

// region help-desk
fun helpDesk(model: ChatModel): SimpleAgent = createAgent {
    this.model = model
    checkpointer = InMemoryCheckpointer()
    tools { // results stay in every request
        writeTool<Refund>(
            "refund_order", "Pays an order back",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.orderId}" },
        ) { refund, _, key -> payments.refund(refund.orderId, key) }
    }
    middleware {
        use(oldToolResultsMiddleware(keepExchanges = 3) { // results older than the last 3 questions leave the request
            readTool<Topic>("search_handbook", "Searches the staff handbook") { topic -> handbook.search(topic.words) }
        })
    }
}
// endregion

class OldToolResultsGuideTest {
    @Test
    fun `the desk sends the searches of its last three questions and every refund`() = runBlocking {
        val model = FakeModel { request ->
            val step = when {
                request.step > 0 -> FakeStep.reply("done")
                request.messages.count { it is Message.User } == 1 -> FakeStep.toolCall("refund_order", """{"orderId":"7"}""")
                else -> FakeStep.toolCall("search_handbook", """{"words":"returns"}""")
            }
            FakeModel.ofSteps(step).complete(request)
        }
        val desk = helpDesk(model)
        repeat(6) { desk.invoke("Question ${it + 1}", "chat-1") }

        val results = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("refund_order") + List(5) { "search_handbook" }, results.map { it.toolName })
        assertEquals(listOf(false, true, true, false, false, false), results.map { "no longer shown" in it.text })
    }
}
