@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.pdfchat

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.measureTime
import kotlin.time.measureTimedValue

/** Thirty questions in one conversation about a file of 400 pages, each about another page. */
class LongPdfChatTest {
    @TempDir
    lateinit var dir: Path

    private val ann = User("acme")

    /** The word only page [page] has. */
    private fun unit(page: Int) = "unit${page.toString().padStart(4, '0')}"

    /** 400 pages of 40 lines each: one line holds the page's own fact, the others are the same on every page. */
    private fun longPdf(): Path = dir.resolve("manual.pdf").also { file ->
        PDDocument().use { document ->
            val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (number in 1..PAGES) {
                val page = PDPage().also(document::addPage)
                PDPageContentStream(document, page).use { content ->
                    content.beginText()
                    content.setFont(font, 9f)
                    content.newLineAtOffset(40f, 760f)
                    for (line in 1..40) {
                        content.showText(if (line == 20) "The service code of ${unit(number)} is ${number * 7919 % 100_000}." else FILLER)
                        content.newLineAtOffset(0f, -17f)
                    }
                    content.endText()
                }
            }
            document.save(file.toFile())
        }
    }

    /** Every character a provider would be sent: the messages, the tools with their schemas, and the answer's schema. */
    private fun ModelRequest.characters(): Int =
        messages.sumOf { message ->
            when (message) {
                is Message.System -> message.text.length
                is Message.User -> message.text.length
                is Message.Assistant -> message.text.length + message.toolCalls.sumOf { it.name.length + it.arguments.toString().length }
                is Message.ToolOutput -> message.text.length
            }
        } + tools.sumOf { it.name.length + it.description.length + it.parameters.toString().length } + (responseSchema?.toString()?.length ?: 0)

    private fun ModelRequest.question() = messages.filterIsInstance<Message.User>().last().text

    /**
     * Searches for the unit the question names and cites the passage of that unit's page. A question that starts with
     * `Again` is answered without a search, with [remembered], as a model does that trusts what it read earlier.
     */
    private fun model(remembered: () -> String) = FakeModel { request ->
        val asked = Regex("unit\\d{4}").find(request.question())!!.value
        val step = when {
            request.question().startsWith("Again") -> FakeStep.reply("""{"text":"As before.","citations":[${remembered()}]}""")
            request.step == 0 -> FakeStep.toolCall("search", """{"query":"service code $asked"}""")
            else -> {
                val found = request.messages.filterIsInstance<Message.ToolOutput>().last().text
                val (id, locator) = Regex(""""id":"([^"]+)","document":"[^"]+","locator":"([^"]+)","hash":"[^"]+","text":"[^"]*$asked""").find(found)?.destructured
                    ?: error("The search for $asked did not return its page: ${found.take(400)}")
                FakeStep.reply("""{"text":"See the file.","citations":[{"passageId":"$id","locator":"$locator"}]}""")
            }
        }
        FakeModel.ofSteps(step).complete(request)
    }

    @Test
    fun `the thirtieth question on a file of 400 pages`() = runBlocking<Unit> {
        var firstCitation = ""
        val model = model { firstCitation }
        val chat = PdfChat(model)
        val file = longPdf()

        val (pdf, indexing) = measureTimedValue { chat.upload("manual.pdf", file, ann) }
        assertEquals(PAGES to emptyList(), pdf.pageCount to pdf.pagesWithoutText)

        val pages = (1..30).map { 1 + (it * 131) % PAGES }
        assertEquals(30, pages.toSet().size)
        val answers = mutableListOf<CheckedAnswer>()
        val asking = measureTime {
            pages.forEach { page -> answers += chat.ask("What is the service code of ${unit(page)}?", ann, "chat-1") }
        }

        // The model requests that end each turn: the question, the search and its result are in them.
        val closing = model.requests.filter { it.step == 1 }
        assertEquals(30, closing.size)
        val sizes = closing.map { it.characters() }
        println("B LongPdfChatTest: OBSERVED indexing $PAGES pages took $indexing, 30 turns took $asking; request characters " +
            listOf(1, 10, 20, 26, 27, 30).joinToString { "turn $it: ${sizes[it - 1]}" } + "; tool outputs in request 30: " +
            closing.last().messages.filterIsInstance<Message.ToolOutput>().size)
        answers.forEachIndexed { at, answer ->
            assertEquals(listOf("manual.pdf, page ${pages[at]}"), answer.sources.map { "${it.documentId}, ${it.locator}" }, "question ${at + 1}")
        }

        // A page the first turn's search returned is in the conversation, but no tool returned it in this run.
        firstCitation = """{"passageId":"${answers.first().sources.single().passageId}","locator":"page ${pages.first()}"}"""
        val refused = assertFailsWith<IllegalStateException> { chat.ask("Again: what is the service code of ${unit(pages.first())}?", ann, "chat-1") }
        assertContains(refused.message!!, "page ${pages.first()}")

        // What bounds the request: the example's InMemoryCheckpointer keeps the last 100 messages, which is 25 earlier turns
        // of four messages, so a request holds at most 26 search results of at most 8,000 characters (searchTools' maxChars).
        // The bound is those plus 12,000 for the prompt, the tools, the schema, the questions and the answers.
        assertEquals(26, closing.last().messages.filterIsInstance<Message.ToolOutput>().size)
        assertTrue(sizes.last() < REQUEST_BOUND, "request 30 has ${sizes.last()} characters")
        assertTrue(sizes[29] - sizes[26] < 2_000, "requests 27 to 30 grew: ${sizes.subList(26, 30)}")
    }

    private companion object {
        const val PAGES = 400
        const val REQUEST_BOUND = 26 * 8_000 + 12_000
        const val FILLER = "This line is the same on every page of the manual and says nothing about any single unit at all."
    }
}
