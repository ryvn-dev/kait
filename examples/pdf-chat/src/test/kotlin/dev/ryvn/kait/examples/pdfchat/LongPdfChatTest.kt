@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.pdfchat

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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

/** Questions about a file of 400 pages: thirty in one conversation, each about another page, and three of other kinds. */
class LongPdfChatTest {
    @TempDir
    lateinit var dir: Path

    private val ann = User("acme")

    private fun serviceCode(page: Int) = page * 7919 % 100_000

    /** The word only page [page] has. */
    private fun unit(page: Int) = "unit${page.toString().padStart(4, '0')}"

    /** 400 pages of 40 lines each: one line holds the page's own fact, [others] some more, the rest is the same everywhere. */
    private fun longPdf(others: Map<Pair<Int, Int>, String> = emptyMap()): Path = dir.resolve("manual.pdf").also { file ->
        PDDocument().use { document ->
            val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
            for (number in 1..PAGES) {
                val page = PDPage().also(document::addPage)
                PDPageContentStream(document, page).use { content ->
                    content.beginText()
                    content.setFont(font, 9f)
                    content.newLineAtOffset(40f, 760f)
                    for (line in 1..40) {
                        val fact = "The service code of ${unit(number)} is ${serviceCode(number)}."
                        content.showText(if (line == 20) fact else others[number to line] ?: FILLER)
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
        var tenthCitation = ""
        val model = model { tenthCitation }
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
            listOf(1, 5, 6, 10, 20, 30).joinToString { "turn $it: ${sizes[it - 1]}" } + "; tool outputs in request 30: " +
            closing.last().messages.filterIsInstance<Message.ToolOutput>().size)
        answers.forEachIndexed { at, answer ->
            assertEquals(listOf("manual.pdf, page ${pages[at]}"), answer.sources.map { "${it.documentId}, ${it.locator}" }, "question ${at + 1}")
        }

        // What bounds the request: it holds the search results of its last 6 questions, at most 8,000 characters each
        // (searchTools' maxChars), and one line for each older one. The bound is those plus 12,000 for the prompt, the tools,
        // the schema and the first questions and answers, and 1,000 for every question more.
        assertEquals(List(30) { minOf(it + 1, 6) }, closing.map { request -> request.results().count { !it.leftOut() } })
        assertEquals(20, closing.last().results().count { it.leftOut() }, "the checkpointer keeps 100 messages, which is 25 earlier questions")
        sizes.forEachIndexed { at, size -> assertTrue(size < REQUEST_BOUND + 1_000 * maxOf(at - 5, 0), "request ${at + 1} has $size characters") }

        // The model still reads what it answered to question 10, but no tool returned that page in this run.
        val tenth = closing[9].results().last().text
        tenthCitation = """{"passageId":"${answers[9].sources.single().passageId}","locator":"page ${pages[9]}"}"""
        val refused = assertFailsWith<IllegalStateException> { chat.ask("Again: what is the service code of ${unit(pages[9])}?", ann, "chat-1") }
        assertContains(refused.message!!, "page ${pages[9]}")
        val again = model.requests.last()
        assertContains(again.question(), "Again")
        assertEquals(5, again.results().count { !it.leftOut() })
        assertTrue(again.messages.any { it is Message.User && unit(pages[9]) in it.text && "Again" !in it.text }, "question 10 is no longer sent")
        assertTrue(again.results().none { it.text == tenth }, "the search result of question 10 is still sent")
    }

    private fun ModelRequest.results() = messages.filterIsInstance<Message.ToolOutput>()

    private fun Message.ToolOutput.leftOut() = "no longer shown" in text

    private fun Message.ToolOutput.json() = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.string(key: String) = get(key)?.jsonPrimitive?.content

    private fun Message.ToolOutput.passages() = json().getValue("passages").jsonArray.map { it.jsonObject }

    private fun answer(text: String, passages: List<JsonObject>) = FakeStep.reply(
        buildJsonObject {
            put("text", text)
            putJsonArray("citations") {
                passages.forEach { passage ->
                    addJsonObject {
                        put("passageId", passage.string("id"))
                        put("locator", passage.string("locator"))
                    }
                }
            }
        }.toString(),
    )

    /** What the tools returned to the question that [request] ends with. */
    private fun outputsOfTurn(request: ModelRequest) =
        request.messages.takeLastWhile { it !is Message.User }.filterIsInstance<Message.ToolOutput>()

    /** Tries the ranked search, then reads every page of the exact one, and counts and cites the pages of the file. */
    private fun countPages(request: ModelRequest): FakeStep {
        val outputs = outputsOfTurn(request)
        if (outputs.isEmpty()) return FakeStep.toolCall("search", """{"query":"penalty"}""")
        val exact = outputs.drop(1)
        val next = exact.lastOrNull()?.json()?.string("next")
        if (exact.isEmpty() || next != null) {
            return FakeStep.toolCall("find_text", """{"terms":["penalty"]${next?.let { ""","cursor":"$it"""" }.orEmpty()}}""")
        }
        val pages = exact.flatMap { it.passages() }.distinctBy { it.string("locator") }
        return answer("${pages.size} pages mention it.", pages)
    }

    private fun quoteClause(request: ModelRequest): FakeStep {
        val found = outputsOfTurn(request).lastOrNull()
            ?: return FakeStep.toolCall("find_text", """{"terms":["changes this manual with a notice of ninety days"]}""")
        val hit = found.passages().single()
        val clause = Regex("The maker.*?days\\.", RegexOption.DOT_MATCHES_ALL).find(hit.string("excerpt")!!)!!.value
        return answer(clause.replace('\n', ' '), listOf(hit))
    }

    private fun readPage(request: ModelRequest): FakeStep {
        val outputs = outputsOfTurn(request)
        if (outputs.isEmpty()) return FakeStep.toolCall("list_documents", "{}")
        val document = outputs.first().json().getValue("documents").jsonArray.single().jsonObject.string("id")
        if (outputs.size == 1) return FakeStep.toolCall("read_at", """{"document":"$document","locator":"page 321"}""")
        val fact = Regex("service code of \\w+ is (\\d+)")
        val passage = outputs.last().passages().first { fact.containsMatchIn(it.string("text")!!) }
        return answer("The code is ${fact.find(passage.string("text")!!)!!.groupValues[1]}.", listOf(passage))
    }

    @Test
    fun `a count, an exact wording and one page of a file of 400`() = runBlocking<Unit> {
        val withPenalty = (17..PAGES step 17).toList()
        val penalties = withPenalty.associate {
            (it to 30) to if (it % 2 == 0) "A penalty is due for a late part." else "PENALTY: see the price list."
        }
        val clause = mapOf((250 to 3) to "The maker changes this manual with a notice", (250 to 4) to "of ninety days.")
        val model = FakeModel { request ->
            val step = when {
                "penalty" in request.question() -> countPages(request)
                "wording" in request.question() -> quoteClause(request)
                else -> readPage(request)
            }
            FakeModel.ofSteps(step).complete(request)
        }
        val chat = PdfChat(model)
        chat.upload("manual.pdf", longPdf(penalties + clause), ann)

        val count = chat.ask("How many pages mention a penalty?", ann, "chat-1")
        val quoted = chat.ask("What is the exact wording on the notice for a change of the manual?", ann, "chat-1")
        val read = chat.ask("What is the service code on page 321?", ann, "chat-1")

        assertEquals("23 pages mention it.", count.text)
        assertEquals(withPenalty.map { "page $it" }, count.sources.map { it.locator }.sortedBy { it.substringAfter(' ').toInt() })
        assertEquals("The maker changes this manual with a notice of ninety days.", quoted.text)
        assertEquals(listOf("page 250"), quoted.sources.map { it.locator })
        assertEquals("The code is ${serviceCode(321)}.", read.text)
        assertEquals(listOf("page 321"), read.sources.map { it.locator })
        val outputs = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(
            listOf("search", "find_text", "find_text", "find_text", "list_documents", "read_at"),
            outputs.map { it.toolName },
        )
        assertEquals(5, outputs.first().passages().size, "the ranked search shows its best five passages of the 23 pages")
        assertContains(model.requests.first().messages.filterIsInstance<Message.System>().first().text, "every occurrence: find_text")
    }

    private companion object {
        const val PAGES = 400
        const val REQUEST_BOUND = 6 * 8_000 + 12_000
        const val FILLER = "This line is the same on every page of the manual and says nothing about any single unit at all."
    }
}
