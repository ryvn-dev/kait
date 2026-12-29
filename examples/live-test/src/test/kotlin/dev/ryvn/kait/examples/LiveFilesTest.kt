package dev.ryvn.kait.examples

import java.io.ByteArrayInputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The files that the live test builds and the steps it is asked for; nothing here calls a provider. */
class LiveFilesTest {
    @Test
    fun `the picture is a PNG that is blue all over`() {
        val image = ImageIO.read(ByteArrayInputStream(bluePng()))
        val colours = (0 until image.width).flatMap { x -> (0 until image.height).map { y -> image.getRGB(x, y) and 0xFFFFFF } }.toSet()
        assertEquals(setOf(0x0000FF), colours)
    }

    @Test
    fun `the PDF holds the sentence, and its table names the place of each object`() {
        val pdf = onePagePdf("The cat is called Marzipan.").toString(Charsets.US_ASCII)
        assertTrue(pdf.startsWith("%PDF-"))
        assertContains(pdf, "(The cat is called Marzipan.) Tj")
        val table = pdf.substringAfter("startxref\n").substringBefore("\n").toInt()
        assertTrue(pdf.startsWith("xref\n0 6\n", table))
        val offsets = pdf.substring(table).lines().filter { it.endsWith(" 00000 n ") }.map { it.take(10).toInt() }
        assertEquals(5, offsets.size)
        offsets.forEachIndexed { index, at -> assertTrue(pdf.startsWith("${index + 1} 0 obj\n", at), "object ${index + 1} is not at $at") }
        val content = pdf.substringAfter("stream\n").substringBefore("\nendstream")
        assertContains(pdf, "/Length ${content.length} ")
        assertFailsWith<IllegalArgumentException> { onePagePdf("a (b)") }
    }

    @Test
    fun `no question has the word that its answer is checked for`() {
        for (step in fileSteps().values) assertFalse(step.question.contains(step.expected, ignoreCase = true), step.title)
    }

    @Test
    fun `the steps are all of them, or the ones that are named`() {
        assertEquals((1..6).toSet(), stepsIn(null))
        assertEquals((1..6).toSet(), stepsIn(" "))
        assertEquals(setOf(5, 6), stepsIn("5, 6"))
        for (wrong in listOf("7", "five", ",")) assertFailsWith<IllegalStateException>(wrong) { stepsIn(wrong) }
    }
}
