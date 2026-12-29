@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InputFile
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.UserInput
import dev.ryvn.kait.invoke
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** One step that sends a file: the reply has to have [expected] in it, a word that the [question] does not have. */
internal class FileStep(val title: String, val file: InputFile, val question: String, val expected: String)

internal enum class FileStepEnd { Ok, Mismatch, Failed, Skipped }

private const val PDF_SENTENCE = "The lighthouse cat is called Marzipan."

/** The steps that send a file, by their number. */
internal fun fileSteps(): Map<Int, FileStep> = mapOf(
    5 to FileStep(
        "A picture",
        InputFile.of(bluePng(), name = "colour.png"),
        "Which colour fills this picture? Answer with one word.",
        "blue",
    ),
    6 to FileStep(
        "A PDF",
        InputFile.of(onePagePdf(PDF_SENTENCE), name = "note.pdf"),
        "What is the lighthouse cat called in this document? Answer with one word.",
        "Marzipan",
    ),
)

/** Sends [step] to [agent] and prints the reply and whether it is the expected one; a failed call ends the step, not the program. */
internal suspend fun runFileStep(agent: SimpleAgent, step: FileStep): FileStepEnd = try {
    val result = agent.invoke(UserInput(step.question, listOf(step.file)))
    println(result.text)
    println("usage: ${result.usage}, finish: ${result.finishReason}")
    if (result.text.contains(step.expected, ignoreCase = true)) {
        println("OK")
        FileStepEnd.Ok
    } else {
        println("MISMATCH: expected ${step.expected}")
        FileStepEnd.Mismatch
    }
} catch (e: KaitException) {
    val message = e.message.orEmpty().lines().joinToString(" ") { it.trim() }
    // KAIT-E212: the provider module does not send this type on this API, and nothing was sent.
    if (e.code == "KAIT-E212") {
        println("SKIPPED: this API takes no such file. $message")
        FileStepEnd.Skipped
    } else {
        println("FAILED: $message")
        FileStepEnd.Failed
    }
}

/** The numbers in [text], a list such as `5,6`; all steps when it is null or blank. */
internal fun stepsIn(text: String?): Set<Int> {
    if (text.isNullOrBlank()) return ALL_STEPS.toSet()
    return text.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map { step ->
        step.toIntOrNull()?.takeIf { it in ALL_STEPS }
            ?: error("KAIT_LIVE_STEPS takes step numbers from 1 to ${ALL_STEPS.last} with commas between them, got '$step'.")
    }.toSet().ifEmpty { error("KAIT_LIVE_STEPS names no step.") }
}

private val ALL_STEPS = 1..6

/** A PNG of 64 by 64 pixels, all of them blue. */
internal fun bluePng(): ByteArray {
    val image = BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)
    for (x in 0 until image.width) for (y in 0 until image.height) image.setRGB(x, y, 0x0000FF)
    return ByteArrayOutputStream().also { check(ImageIO.write(image, "png", it)) { "This JDK writes no PNG." } }.toByteArray()
}

/** A PDF of one page with [sentence] on it, in plain ASCII without `(`, `)` or a backslash, which a PDF text would escape. */
internal fun onePagePdf(sentence: String): ByteArray {
    require(sentence.all { it in ' '..'~' && it !in "()\\" }) { "The sentence has a character that this PDF does not write." }
    val content = "BT /F1 24 Tf 72 720 Td ($sentence) Tj ET"
    val objects = listOf(
        "<< /Type /Catalog /Pages 2 0 R >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        "<< /Length ${content.length} >>\nstream\n$content\nendstream",
    )
    val pdf = StringBuilder("%PDF-1.4\n")
    val offsets = objects.mapIndexed { index, body ->
        pdf.length.also { pdf.append("${index + 1} 0 obj\n$body\nendobj\n") }
    }
    val table = pdf.length
    // Each line of the table is 20 bytes, with the space before its end.
    pdf.append("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n")
    offsets.forEach { pdf.append("${it.toString().padStart(10, '0')} 00000 n \n") }
    pdf.append("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$table\n%%EOF\n")
    return pdf.toString().toByteArray(Charsets.US_ASCII)
}
