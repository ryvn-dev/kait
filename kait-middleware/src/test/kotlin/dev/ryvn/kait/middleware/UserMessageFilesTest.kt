@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.Message
import dev.ryvn.kait.TokenEstimator
import dev.ryvn.kait.UserInput
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryFileStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.invoke
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A user message with a picture on its way through the middleware of this module. */
class UserMessageFilesTest {
    @Serializable
    private data class Query(val about: String = "")

    private val picture = InputFile.of("a picture".toByteArray(), name = "receipt.png", mediaType = "image/png")

    @Test
    fun `text and picture pass the guardrail, the summary, the old results and the output limit unchanged`() = runBlocking {
        val checked = mutableListOf<String>()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"about":"tax"}"""), FakeStep.reply("one"),
            FakeStep.toolCall("search", """{"about":"tip"}"""), FakeStep.reply("two"),
        )
        val agent = createAgent {
            this.model = model
            checkpointer = InMemoryCheckpointer()
            fileStore = InMemoryFileStore()
            middleware {
                use(inputGuardrailMiddleware("words") { text: String -> checked += text; GuardrailResult.Pass })
                use(summarizationMiddleware(FakeModel.scripted("unused"), triggerTokens = 100_000))
                use(oldToolResultsMiddleware(keepExchanges = 1) { readTool<Query>("search", "Searches the files") { "found ".repeat(100) } })
                use(toolOutputLimitMiddleware(maxChars = 50))
            }
        }

        agent.invoke(UserInput("What did I pay?", listOf(picture)), "c1")
        assertEquals("two", agent.invoke("And the tip?", "c1").text)

        assertEquals(listOf("What did I pay?", "And the tip?"), checked, "the guardrail reads the text and not the picture")
        val asked = model.requests.map { request -> request.messages.filterIsInstance<Message.User>().first() }
        val part = assertIs<FileContentPart>(asked.first().parts.single())
        assertEquals("receipt.png" to "image/png", part.name to part.mediaType)
        assertEquals(List(4) { asked.first() }, asked)
    }

    @Test
    fun `a summary request names the file of a message it replaces, and later calls carry the summary alone`() = runBlocking {
        val summarizer = FakeModel.scripted("The user showed a receipt.")
        val model = FakeModel.scripted("12 euros", "yesterday")
        val agent = createAgent {
            this.model = model
            checkpointer = InMemoryCheckpointer()
            fileStore = InMemoryFileStore()
            middleware { use(summarizationMiddleware(summarizer, triggerTokens = 3, keepMessages = 1, estimator = TokenEstimator { it.size })) }
        }

        agent.invoke(UserInput("What did I pay?", listOf(picture)), "c1")
        agent.invoke("When?", "c1")

        val transcript = assertIs<Message.User>(summarizer.requests.single().messages.last())
        assertEquals(Message.User("User: What did I pay?\n[file receipt.png, image/png, 9 bytes]\n\nAssistant: 12 euros"), transcript)
        val asked = model.requests.last().messages.filterIsInstance<Message.User>()
        assertTrue(asked.all { it.parts.isEmpty() }, asked.toString())
    }
}
