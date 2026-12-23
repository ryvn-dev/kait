package dev.ryvn.kait.rag.pdf

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.encryption.AccessPermission
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.DeflaterOutputStream

/** A page that holds one image and no text. */
internal val SCAN: String? = null

/** Writes a PDF with one page for each of [pages]: its lines, or an image for [SCAN]. */
internal fun Path.pdf(vararg pages: String?, change: PDDocument.() -> Unit = {}): Path = also { file ->
    PDDocument().use { document ->
        val font = PDType1Font(Standard14Fonts.FontName.HELVETICA)
        val image = LosslessFactory.createFromImage(document, BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB))
        pages.forEach { text ->
            val page = PDPage().also(document::addPage)
            PDPageContentStream(document, page).use { content ->
                if (text == null) {
                    content.drawImage(image, 50f, 50f, 500f, 700f)
                } else if (text.isNotEmpty()) {
                    content.beginText()
                    content.setFont(font, 11f)
                    content.setLeading(14f)
                    content.newLineAtOffset(50f, 740f)
                    text.lines().forEach { line ->
                        content.showText(line)
                        content.newLine()
                    }
                    content.endText()
                }
            }
        }
        document.change()
        document.save(file.toFile())
    }
}

internal fun PDDocument.protect(ownerPassword: String, userPassword: String, mayExtract: Boolean = true) = protect(
    StandardProtectionPolicy(ownerPassword, userPassword, AccessPermission().apply { setCanExtractContent(mayExtract) })
        .apply { encryptionKeyLength = 256 },
)

/** A PDF written by hand: [objects] are numbered from 1, and the first is the catalog. */
internal fun Path.rawPdf(vararg objects: ByteArray): Path = also { file ->
    val out = ByteArrayOutputStream()
    out.write("%PDF-1.7\n".toByteArray())
    val offsets = objects.mapIndexed { index, body ->
        out.size().also {
            out.write("${index + 1} 0 obj\n".toByteArray())
            out.write(body)
            out.write("\nendobj\n".toByteArray())
        }
    }
    val xref = out.size()
    out.write("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n".toByteArray())
    offsets.forEach { out.write("%010d 00000 n \n".format(it).toByteArray()) }
    out.write("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n".toByteArray())
    Files.write(file, out.toByteArray())
}

internal fun obj(text: String): ByteArray = text.toByteArray()

internal fun stream(dictionary: String, data: ByteArray): ByteArray =
    "<< $dictionary /Length ${data.size} >>\nstream\n".toByteArray() + data + "\nendstream".toByteArray()

/** One page whose content stream is [content]; [more] are the objects from number 6. */
internal fun Path.onePage(content: ByteArray, resources: String = "", vararg more: ByteArray): Path = rawPdf(
    obj("<< /Type /Catalog /Pages 2 0 R >>"),
    obj("<< /Type /Pages /Kids [3 0 R] /Count 1 >>"),
    obj("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> $resources >> >>"),
    content,
    obj("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"),
    *more,
)

internal fun shown(text: String): String = "BT /F1 12 Tf 50 700 Td ($text) Tj ET\n"

/** [megabytes] of spaces, deflated to about a thousandth. */
internal fun deflatedSpaces(megabytes: Int): ByteArray = deflated { out ->
    val block = ByteArray(1_000_000) { ' '.code.toByte() }
    repeat(megabytes) { out(block) }
}

internal fun deflated(write: ((ByteArray) -> Unit) -> Unit): ByteArray = ByteArrayOutputStream().also { bytes ->
    DeflaterOutputStream(bytes).use { out -> write { out.write(it) } }
}.toByteArray()
