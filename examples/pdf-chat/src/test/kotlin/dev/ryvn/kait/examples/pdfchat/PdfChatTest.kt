@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.pdfchat

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class PdfChatTest {
    @TempDir
    lateinit var dir: Path

    private val ann = User("acme")
    private val bob = User("globex")

    /** A PDF with one page for each text, and an image where the text is null. */
    private fun pdf(name: String, vararg pages: String?): Path = dir.resolve(name).also { file ->
        PDDocument().use { document ->
            val image = LosslessFactory.createFromImage(document, BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB))
            pages.forEach { text ->
                val page = PDPage().also(document::addPage)
                PDPageContentStream(document, page).use { content ->
                    if (text == null) {
                        content.drawImage(image, 50f, 50f, 500f, 700f)
                    } else {
                        content.beginText()
                        content.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                        content.newLineAtOffset(50f, 700f)
                        content.showText(text)
                        content.endText()
                    }
                }
            }
            document.save(file.toFile())
        }
    }

    private fun ModelRequest.lastResult() = messages.filterIsInstance<Message.ToolOutput>().last().text

    /** Searches for [query] and answers with the first passage found, cited on [page] or where it is. */
    private fun modelThatCites(query: String, page: String? = null) = FakeModel { request ->
        val step = if (request.step == 0) {
            FakeStep.toolCall("search", """{"query":"$query"}""")
        } else {
            val (id, locator) = Regex(""""id":"([^"]+)".*?"locator":"([^"]+)"""").find(request.lastResult())!!.destructured
            FakeStep.reply("""{"text":"See the file.","citations":[{"passageId":"$id","locator":"${page ?: locator}"}]}""")
        }
        FakeModel.ofSteps(step).complete(request)
    }

    @Test
    fun `an answer names the file and the page it rests on`() = runTest {
        val chat = PdfChat(modelThatCites("notice period"))
        chat.upload("lease.pdf", pdf("a.pdf", "The rent is 900 euros.", "Pets are welcome.", "The notice period is three months."), ann)

        val answer = chat.ask("What is the notice period?", ann, "chat-1")

        assertEquals(listOf("lease.pdf, page 3"), answer.sources.map { "${it.documentId}, ${it.locator}" })
    }

    @Test
    fun `a page that no tool returned in this run is caught`() = runTest {
        val chat = PdfChat(modelThatCites("rent", page = "page 2"))
        chat.upload("lease.pdf", pdf("a.pdf", "The rent is 900 euros.", "Pets are welcome."), ann)

        val refused = assertFailsWith<IllegalStateException> { chat.ask("What is the rent?", ann, "chat-1") }

        assertContains(refused.message!!, "page 2")
    }

    @Test
    fun `a scanned page is reported to the application and to the model`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"deposit"}"""),
            FakeStep.reply("""{"text":"Not found, but page 2 of lease.pdf has no text to read.","citations":[]}"""),
        )
        val chat = PdfChat(model)

        val pdf = chat.upload("lease.pdf", pdf("a.pdf", "The rent is 900 euros.", null), ann)
        chat.ask("What is the deposit?", ann, "chat-1")

        assertEquals(listOf(2), pdf.pagesWithoutText)
        assertContains(model.requests.last().lastResult(), "lease.pdf: No text could be read on some pages")
        assertContains(model.requests.last().lastResult(), "Pages: 2.")
        assertEquals(
            "KAIT-E238",
            assertFailsWith<KaitConfigurationException> { chat.upload("scan.pdf", pdf("b.pdf", null), ann) }.code,
        )
    }

    @Test
    fun `an answer that cites the report of pages without text comes back without it as a source`() = runTest {
        val chat = PdfChat(modelThatCites("deposit"))
        chat.upload("lease.pdf", pdf("a.pdf", "The rent is 900 euros.", null), ann)

        val answer = chat.ask("What is the deposit?", ann, "chat-1")

        assertEquals("See the file.", answer.text)
        assertEquals(emptyList(), answer.sources.map { "${it.documentId}, ${it.locator}" })
    }

    @Test
    fun `a made-up passage is caught, beside a cited report too`() = runTest {
        val report = """{"passageId":"pages-without-text","locator":"pages without text"}"""
        val madeUp = """{"passageId":"lease.pdf#7-0123456789ab","locator":"page 7"}"""
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"deposit"}"""),
            FakeStep.reply("""{"text":"Two months.","citations":[$report,$madeUp]}"""),
        )
        val chat = PdfChat(model)
        chat.upload("lease.pdf", pdf("a.pdf", "The rent is 900 euros.", null), ann)

        val refused = assertFailsWith<IllegalStateException> { chat.ask("What is the deposit?", ann, "chat-1") }

        assertContains(refused.message!!, "page 7")
        assertFalse("pages without text" in refused.message!!, refused.message)
    }

    @Test
    fun `another tenant's file is never returned, not even as a page without text`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", """{"query":"rent of tenant acme"}"""),
            FakeStep.toolCall("read_passage", """{"id":"pages-without-text"}"""),
            FakeStep.reply("""{"text":"Your files do not say.","citations":[]}"""),
        )
        val chat = PdfChat(model)
        chat.upload("merger.pdf", pdf("a.pdf", "The rent is 900 euros.", null), ann)

        chat.ask("What does acme pay?", bob, "chat-1")

        val results = model.requests.last().messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(2, results.size)
        // Each result starts with a random hex number, which can hold "900" but no space.
        assertFalse(results.any { "merger" in it.text || "900 euros" in it.text })
    }

    @Test
    fun `the code in the README of kait-rag-pdf is this example's`() {
        val source = File("src/main/kotlin/dev/ryvn/kait/examples/pdfchat/PdfChat.kt").readText()
        val shown = File("../../kait-rag-pdf/README.md").readText().substringAfter("PdfChat.kt#chat -->\n```kotlin\n").substringBefore("```").trim()
        val region = source.substringAfter("// region chat\n").substringBefore("// endregion").trim()

        assertEquals(region, shown.substring(shown.indexOf("class User")))
        shown.substringBefore("class User").lines().filter { it.isNotBlank() }.forEach { assertContains(source.lines(), it) }
    }
}
