@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class ToldSentencesPinTest {
    private suspend fun summaryRequest(): List<Message> {
        val summarizer = FakeModel.scripted("summary")
        val middleware = summarizationMiddleware<Unit>(
            summarizer,
            triggerTokens = 6,
            keepMessages = 1,
            estimator = TokenEstimator { it.size },
        )
        middleware.beforeModel(
            AgentState(
                listOf(
                    Message.System("Be brief."),
                    Message.User("u1"),
                    Message.Assistant("a1"),
                    Message.ToolOutput("c1", "it failed", isError = true),
                    Message.ToolOutput("c2", "pong"),
                    Message.User("u2"),
                ),
            ),
            Unit,
        )
        return summarizer.requests.single().messages
    }

    @Test
    fun `the default summary prompt is sent to the summarization model`() = runTest {
        assertEquals(
            Message.System(
                "You compress the earlier part of a conversation between a user and an AI assistant so the " +
                    "assistant can continue it. Write a concise summary that keeps the user's goals, decisions " +
                    "made, facts and figures established, tool results that still matter, and open questions. " +
                    "Reply with the summary only.",
            ),
            summaryRequest().first(),
        )
    }

    @Test
    fun `the summary transcript labels system and tool messages`() = runTest {
        assertEquals(
            Message.User(
                "System: Be brief.\n\nUser: u1\n\nAssistant: a1\n\nTool error: it failed\n\nTool result: pong",
            ),
            summaryRequest()[1],
        )
    }

    @Test
    fun `the search tool description is what the model reads`() {
        val middleware = toolSearchMiddleware<Unit> {
            readTool<CityInput>("refund_order", "Pays an order back") { "refunded" }
        }
        val search = middleware.tools.first()
        assertEquals("search_tools", search.spec.name)
        assertEquals(
            "Finds tools that are not in your list. You have more tools than your list shows: search here before " +
                "you say that you cannot do something, and when you want to call a tool that is not in your list. " +
                "The tools it finds are in your list from your next reply on; call them then. No match means that " +
                "no tool fits these words. An error means that the search failed and says nothing about the tools.",
            search.spec.description,
        )
    }

    @Test
    fun `the search query field description is what the model reads`() {
        val middleware = toolSearchMiddleware<Unit> {
            readTool<CityInput>("refund_order", "Pays an order back") { "refunded" }
        }
        val query = middleware.tools.first().spec.parameters
            .getValue("properties").jsonObject
            .getValue("query").jsonObject
        assertEquals(
            "What the tool should do, in a few words, such as \"refund order\".",
            query.getValue("description").jsonPrimitive.content,
        )
    }
}
