@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.pdf

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.rag.SearchScope
import dev.ryvn.kait.rag.chunkPassages
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocumentInformation
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import org.apache.pdfbox.pdmodel.common.PDPageLabelRange
import org.apache.pdfbox.pdmodel.common.PDPageLabels
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript
import org.apache.pdfbox.pdmodel.interactive.action.PDActionLaunch
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationText
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.zip.DeflaterOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class ReadPdfTest {
    @TempDir
    lateinit var dir: Path

    private val file get() = dir.resolve("upload.pdf")
    private val acme = SearchScope("tenant" to "acme")

    private fun refused(code: String, file: Path): KaitConfigurationException {
        val error = assertFailsWith<KaitConfigurationException> { runBlocking { readPdf("lease.pdf", file) } }
        assertEquals(code, error.code, error.toString())
        assertContains(error.message!!, "The PDF 'lease.pdf'")
        return error
    }

    @Test
    fun `each page is a part with its number, counted from 1`() = runTest {
        val pdf = readPdf("lease.pdf", file.pdf("The rent is 900 euros.", "The notice period is\nthree months.", "Pets are welcome."))

        assertEquals(3, pdf.pageCount)
        assertEquals(listOf("page 1", "page 2", "page 3"), pdf.parts.map { it.locator })
        assertEquals("The notice period is\nthree months.", pdf.parts[1].text)
        assertEquals(emptyList(), pdf.pagesWithoutText)
        assertFalse(pdf.extractionRestricted)
    }

    @Test
    fun `the number is the place in the file, not the label the file gives the page`() = runTest {
        val labelled = file.pdf("Preface.", "First chapter.") {
            documentCatalog.cosObject.setItem(
                COSName.getPDFName("PageLabels"),
                PDPageLabels(this).apply {
                    setLabelItem(0, PDPageLabelRange().apply { prefix = "page 99-" })
                },
            )
        }

        assertEquals(listOf("page 1", "page 2"), readPdf("book", labelled).parts.map { it.locator })
    }

    @Test
    fun `a passage stays on its page, and a sentence over a page break is in two halves`() = runTest {
        val long = (1..20).joinToString("\n") { "Clause $it says one thing about the lease." }
        val pdf = readPdf("lease.pdf", file.pdf("$long\nThe deposit is", "two months of rent.\n$long"))

        val passages = chunkPassages(pdf.documentId, pdf.parts, acme, maxChars = 200, overlapChars = 40)

        assertTrue(passages.size > 6)
        assertEquals(setOf("page 1", "page 2"), passages.map { it.locator }.toSet())
        assertTrue(passages.last { it.locator == "page 1" }.text.endsWith("The deposit is"))
        assertTrue(passages.first { it.locator == "page 2" }.text.startsWith("two months of rent."))
        assertFalse(passages.any { "The deposit is" in it.text && "two months" in it.text })
    }

    @Test
    fun `every operator that shows text is read`() = runTest {
        val quotes = "BT /F1 12 Tf 14 TL 50 700 Td (The rent) Tj (is 900) ' 0 0 (euros.) \" T* [(Pets) -900 (welcome.)] TJ ET"

        assertEquals("The rent\nis 900\neuros.\nPets welcome.", readPdf("lease.pdf", file.onePage(stream("", obj(quotes)))).parts.single().text)
    }

    @Test
    fun `text is as the parser gives it, with hyphens at line ends`() = runTest {
        val pdf = readPdf("lease.pdf", file.pdf("The agree-\nment ends."))

        assertEquals("The agree-\nment ends.", pdf.parts.single().text)
    }

    @Test
    fun `pages without text are listed and the last part names them`() = runTest {
        val pdf = readPdf("lease.pdf", file.pdf("The rent is 900.", SCAN, SCAN, "Pets are welcome.", ""))

        assertEquals(5, pdf.pageCount)
        assertEquals(listOf(2, 3, 5), pdf.pagesWithoutText)
        assertEquals(listOf("page 1", "page 4", "pages without text"), pdf.parts.map { it.locator })
        assertContains(pdf.parts.last().text, "Pages: 2-3, 5.")
    }

    @Test
    fun `a file without any text is refused, not indexed as empty`() {
        val error = refused("KAIT-E238", file.pdf(SCAN, SCAN))
        assertContains(error.message!!, "any of its 2 pages")
        assertContains(error.message!!, "OCR")
    }

    @Test
    fun `a file that needs a password has a code of its own`() {
        val error = refused("KAIT-E235", file.pdf("Secret.") { protect("owner", "user") })
        assertContains(error.message!!, "password")
    }

    @Test
    fun `a file that opens without a password is read, and says when its author forbade copying`() = runTest {
        val pdf = readPdf("lease.pdf", file.pdf("The rent is 900.") { protect("owner", "", mayExtract = false) })

        assertEquals("The rent is 900.", pdf.parts.single().text)
        assertTrue(pdf.extractionRestricted)
    }

    @Test
    fun `a file that is not a PDF, empty, or cut off is damaged`() {
        refused("KAIT-E236", Files.writeString(file, "Dear tenant, the rent is 900."))
        refused("KAIT-E236", Files.write(file, ByteArray(0)))
        val whole = Files.readAllBytes(file.pdf(*Array(20) { "Page number $it." }))
        for (part in listOf(0.2, 0.5, 0.9, 0.99)) {
            refused("KAIT-E236", Files.write(file, whole.copyOf((whole.size * part).toInt())))
        }
    }

    @Test
    fun `a broken cross-reference table is damage, never a document with pages missing`() {
        val text = String(Files.readAllBytes(file.onePage(stream("", obj(shown("The rent is 900."))))), Charsets.ISO_8859_1)
        runBlocking { assertEquals("The rent is 900.", readPdf("lease.pdf", file).parts.single().text) }

        val start = text.substringAfter("startxref\n").substringBefore("\n")
        refused("KAIT-E236", Files.writeString(file, text.replace("startxref\n$start", "startxref\n7"), Charsets.ISO_8859_1))
        val entry = Regex("""\d{10} 00000 n""").findAll(text).toList()[2].value
        refused("KAIT-E236", Files.writeString(file, text.replace(entry, "0000000001 00000 n"), Charsets.ISO_8859_1))
    }

    @Test
    fun `a page tree with a page missing or a branch used twice is damaged`() {
        val catalog = obj("<< /Type /Catalog /Pages 2 0 R >>")
        val page = obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] >>")
        refused("KAIT-E236", file.rawPdf(catalog, obj("<< /Type /Pages /Kids [9 0 R 3 0 R] /Count 2 >>"), page))
        // Each branch holds the next one twice: 2 to the power of 40 pages.
        val branches = (3..42).map { obj("<< /Type /Pages /Kids [${it + 1} 0 R ${it + 1} 0 R] /Count 2 >>") }
        refused("KAIT-E236", file.rawPdf(catalog, obj("<< /Type /Pages /Kids [3 0 R] /Count 1 >>"), *branches.toTypedArray(), page))
    }

    @Test
    fun `a page that does not say it is one keeps its place, and what is no page is damage`() {
        fun threePages(second: String) = file.rawPdf(
            obj("<< /Type /Catalog /Pages 2 0 R >>"),
            obj("<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 /MediaBox [0 0 612 792] /Resources << /Font << /F1 9 0 R >> >> >>"),
            obj("<< /Type /Page /Parent 2 0 R /Contents 6 0 R >>"),
            obj("<< $second /Parent 2 0 R /Contents 7 0 R >>"),
            obj("<< /Type /Page /Parent 2 0 R /Contents 8 0 R >>"),
            stream("", obj(shown("First"))), stream("", obj(shown("Second"))), stream("", obj(shown("Third"))),
            obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"),
        )

        val pdf = runBlocking { readPdf("lease.pdf", threePages("")) }

        assertEquals(listOf("page 1" to "First", "page 2" to "Second", "page 3" to "Third"), pdf.parts.map { it.locator to it.text })
        refused("KAIT-E236", threePages("/Type /Template"))
    }

    @Test
    fun `a page whose content is damaged is damage, never a page without text or with half of it`() {
        fun twoPages(dictionary: String, content: ByteArray) = file.rawPdf(
            obj("<< /Type /Catalog /Pages 2 0 R >>"),
            obj("<< /Type /Pages /Kids [3 0 R 6 0 R] /Count 2 /MediaBox [0 0 612 792] /Resources << /Font << /F1 5 0 R >> >> >>"),
            obj("<< /Type /Page /Parent 2 0 R /Contents 4 0 R >>"),
            stream("", obj(shown("The rent is 900."))),
            obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"),
            obj("<< /Type /Page /Parent 2 0 R /Contents 7 0 R >>"),
            stream(dictionary, content),
        )
        val packed = deflated { out -> repeat(500) { out(shown("Clause $it: ${it * 7919} euros").toByteArray()) } }
        runBlocking { assertEquals(2, readPdf("lease.pdf", twoPages("/Filter /FlateDecode", packed)).parts.size) }

        val damaged = packed.copyOf().also { it.fill(-1, it.size / 2, it.size / 2 + 40) }
        refused("KAIT-E236", twoPages("/Filter /FlateDecode", damaged))
        refused("KAIT-E236", twoPages("/Filter /DCTDecode", packed))
        refused("KAIT-E236", twoPages("/Filter /Unknown", packed))

        val blank = BufferedImage(8, 8, BufferedImage.TYPE_BYTE_GRAY).apply { raster.setSamples(0, 0, 8, 8, 0, IntArray(64) { ' '.code }) }
        val image = ByteArrayOutputStream().also { ImageIO.write(blank, "jpeg", it) }.toByteArray()
        refused("KAIT-E236", twoPages("/Filter /DCTDecode", image))

        val form = stream("/Type /XObject /Subtype /Form /BBox [0 0 612 792]", obj("<4z " + shown("It ends in May.")))
        refused("KAIT-E236", file.onePage(stream("", obj(shown("The rent is 900.") + "/X1 Do")), "/XObject << /X1 6 0 R >>", form))
    }

    private fun inHex(data: ByteArray) = (data.joinToString("") { "%02x".format(it) } + ">").toByteArray()

    @Test
    fun `compressed data that ends too early is damage, and data that only lacks its end mark is read`() {
        val text = (1..200).joinToString("") { "BT /F1 9 Tf 50 ${780 - 3 * it} Td (Clause $it: ${it * 7919} euros) Tj ET\n" }.toByteArray()
        val packed = deflated { it(text) }
        fun read(filter: String, data: ByteArray) = runBlocking { readPdf("lease.pdf", file.onePage(stream("/Filter $filter", data))) }.parts.single().text
        val whole = read("/FlateDecode", packed)
        assertContains(whole, "Clause 200")

        refused("KAIT-E236", file.onePage(stream("/Filter /FlateDecode", packed.copyOf(packed.size / 2))))
        refused("KAIT-E236", file.onePage(stream("/Filter [/ASCIIHexDecode /FlateDecode]", inHex(packed.copyOf(packed.size / 2)))))

        assertEquals(whole, read("/FlateDecode", packed.copyOf(packed.size - 4)), "without its checksum")
        val flushed = ByteArrayOutputStream().also { DeflaterOutputStream(it, true).apply { write(text) }.flush() }.toByteArray()
        assertEquals(whole, read("/FlateDecode", flushed), "without a last block")
        assertEquals(whole, read("[/ASCIIHexDecode /FlateDecode]", inHex(packed)))
    }

    @Test
    fun `a file that is written to while it is read is damage, and one that is replaced or deleted is read whole`() {
        fun read(change: (Path) -> Unit): PdfDocument {
            file.pdf(*Array(300) { "Clause $it: ${it * 7919} euros. ${"text ".repeat(200)}" })
            val limits = Limits(50_000_000, 2_000, 100_000, 10_000_000, 256_000_000, 60.seconds)
            return extract("lease.pdf", file, limits, Guard(limits), beforePages = { change(file) })
        }

        val cut = assertFailsWith<KaitConfigurationException> { read { Files.newByteChannel(it, StandardOpenOption.WRITE).use { it.truncate(5_000) } } }
        assertEquals("KAIT-E236", cut.code)
        assertContains(cut.cause?.message.orEmpty(), "changed while it was read")

        assertEquals(300, read { Files.move(dir.resolve("new.pdf").pdf("Other"), it, StandardCopyOption.REPLACE_EXISTING) }.parts.size)
        assertEquals(300, read(Files::delete).parts.size)
    }

    @Test
    fun `scripts, actions, links and embedded files are neither run nor read`() {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            server.soTimeout = 300
            val marker = dir.resolve("launched")
            val url = "http://127.0.0.1:${server.localPort}/"
            val hostile = file.pdf("The rent is 900.") {
                documentCatalog.openAction = PDActionJavaScript("app.launchURL('$url')")
                getPage(0).annotations = listOf(
                    PDAnnotationLink().apply {
                        rectangle = PDRectangle(0f, 0f, 600f, 700f)
                        action = PDActionURI().apply { uri = url }
                    },
                    PDAnnotationLink().apply {
                        rectangle = PDRectangle(0f, 0f, 600f, 700f)
                        action = PDActionLaunch().apply {
                            cosObject.setString(COSName.F, "/usr/bin/touch $marker")
                        }
                    },
                )
                val attachment = PDComplexFileSpecification().apply {
                    file = "attached.txt"
                    embeddedFile = PDEmbeddedFile(this@pdf, "The rent is 1.".byteInputStream())
                }
                documentCatalog.names = PDDocumentNameDictionary(documentCatalog).apply {
                    embeddedFiles = PDEmbeddedFilesNameTreeNode().apply { names = mapOf("attached.txt" to attachment) }
                }
            }

            val pdf = runBlocking { readPdf("lease.pdf", hostile) }

            assertEquals(listOf("The rent is 900."), pdf.parts.map { it.text })
            assertFalse(Files.exists(marker))
            assertFailsWith<SocketTimeoutException> { server.accept() }
        }
    }

    @Test
    fun `what a person typed into a form field or a comment is not read`() = runTest {
        val filledIn = file.pdf("Name:") {
            getPage(0).annotations = listOf(
                PDAnnotationText().apply { contents = "Call me" },
                PDAnnotationWidget().apply { cosObject.setString(COSName.V, "Jane Doe") },
            )
        }

        assertEquals("Name:", readPdf("form.pdf", filledIn).parts.single().text)
    }

    @Test
    fun `the title and metadata of the file do not reach the result`() = runTest {
        val titled = file.pdf("The rent is 900.") {
            documentInformation = PDDocumentInformation().apply {
                title = "globex.pdf"
                setCustomMetadataValue("tenant", "globex")
            }
        }

        val pdf = readPdf("lease.pdf", titled)

        assertEquals("lease.pdf", pdf.documentId)
        assertFalse("globex" in pdf.toString() + pdf.parts)
    }

    @Test
    fun `a page that is packed twice is read or refused, and never has no text`() {
        val plain = shown("The rent is 900.").toByteArray()
        val once = deflated { it(plain) }
        val twice = deflated { it(once) }
        fun page(filters: String, data: ByteArray) = file.onePage(stream("/Filter [$filters]", data))
        fun text(filters: String, data: ByteArray) = runBlocking { readPdf("lease", page(filters, data)) }.parts.single().text

        assertEquals("The rent is 900.", text("/FlateDecode /FlateDecode", twice))
        assertEquals("The rent is 900.", text("/FlateDecode /FlateDecode /FlateDecode", deflated { it(twice) }))
        assertEquals("The rent is 900.", text("/ASCIIHexDecode /FlateDecode /FlateDecode", inHex(twice)))
        assertEquals("The rent is 900.", text("/FlateDecode /FlateDecode", once), "named twice by mistake")
        refused("KAIT-E236", page("/FlateDecode /FlateDecode", deflated { it(once.copyOf(once.size / 2)) }))
        refused("KAIT-E236", page("/ASCIIHexDecode /ASCIIHexDecode", inHex(inHex(plain))))
        refused("KAIT-E237", page("/FlateDecode /FlateDecode", deflated { it(deflatedSpaces(70)) }))
    }

    @Test
    fun `a file that cannot be read is refused as such, without its path`() {
        val locked = dir.resolve("locked.pdf").pdf("Text.")
        val files = listOf(dir.resolve("none.pdf"), dir.resolve("none/a.pdf"), dir) + listOf(locked).filter { it.toFile().setReadable(false) && !Files.isReadable(it) }

        files.forEach { path ->
            val refused = assertFailsWith<KaitConfigurationException>("$path") { runBlocking { readPdf("lease", path) } }
            assertEquals("KAIT-E236", refused.code)
            assertContains(refused.message.orEmpty(), "The PDF 'lease' could not be opened")
            assertFalse(dir.toString() in refused.message.orEmpty(), refused.message)
            assertIs<IOException>(refused.cause)
        }
    }

    @Test
    fun `settings that cannot work are refused before the file is opened`() {
        val none = dir.resolve("none.pdf")
        val calls = listOf<suspend () -> Unit>(
            { readPdf(" ", none) },
            { readPdf("a\nb", none) },
            { readPdf("lease", none, maxPages = 0) },
            { readPdf("lease", none, maxDecodedBytes = 3) },
            { readPdf("lease", none, timeout = Duration.INFINITE) },
            { readPdf("lease", none, timeout = Duration.ZERO) },
        )

        calls.forEach { call -> assertEquals("KAIT-E216", assertFailsWith<KaitConfigurationException> { runBlocking { call() } }.code) }
    }
}
