@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CsvFileTest {
    @TempDir
    lateinit var directory: Path

    private fun rows(file: Path) = cells(file, "data").map { row -> row.map { it?.removePrefix("Text:") } }

    private fun rows(text: String) = rows(directory.text("a.csv", text))

    private fun refusal(file: Path): String = assertFailsWith<KaitConfigurationException> { rows(file) }.message.orEmpty()

    private fun refusal(text: String) = refusal(directory.text("a.csv", text))

    @Test
    fun `fields follow RFC 4180`() {
        assertEquals(
            listOf(listOf("a", "b", "c"), listOf("1,5", "say \"hi\"", "two\r\nlines"), listOf(" x ", null, "7\" pipe")),
            rows("a,b,c\r\n\"1,5\",\"say \"\"hi\"\"\",\"two\r\nlines\"\r\n x ,\"\",7\" pipe"),
        )
    }

    @Test
    fun `the separator is the one the first line has most of`() {
        assertEquals(listOf(listOf("a,b", "c", "d"), listOf("1", "2", "3")), rows("\na,b;c;d\n1;2;3\n"))
        assertEquals(listOf(listOf("a", "b"), listOf("1", "2")), rows("a\tb\r1\t2\r"))
        assertEquals(listOf(listOf("name"), listOf("Smith", " J;K;L")), rows("name\nSmith, J;K;L\n"))
        assertEquals(listOf(listOf("a;b;c", "d"), listOf("1", "2")), rows("\"a;b;c\",d\n1,2"))
    }

    @Test
    fun `a first line that states the separator is followed and is no header`() {
        val table = listOf(listOf("a,b,c", "d"), listOf("1", "2"))

        assertEquals(table, rows("sep=;\na,b,c;d\n1;2\n"))
        assertEquals(table, rows("\uFEFFSEP=|\r\na,b,c|d\r\n1|2"))
        assertEquals(table, rows("sep=\t\ra,b,c\td\r1\t2"))
        assertEquals(emptyList(), rows("sep=;"))
        assertContains(refusal("sep=;\r\na;b\r\n\"1\"2;3"), "line 3 has text behind a closing quote")

        assertEquals(listOf(listOf("sep=", "x"), listOf("1")), rows("sep=;x\n1"))
        assertEquals(listOf(listOf("sep=\n;a", "b")), rows("\"sep=\n;a\",b"))
        assertEquals(listOf(listOf("sep=a"), listOf("1")), rows("sep=a\n1"))
        assertEquals(listOf(listOf("sep="), listOf("1", "2")), rows("sep=\n1,2"))
    }

    @Test
    fun `empty lines are skipped and empty fields at the end are left out`() {
        assertEquals(listOf(listOf("a", "b"), listOf(null, "2"), listOf("3")), rows("a,b,,\n\n,,,\n,2\n3,\n\n"))
        assertEquals(emptyList(), rows(""))
    }

    @Test
    fun `a byte order mark names the encoding and another encoding is refused`() {
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16BE, Charsets.UTF_16LE)) {
            val file = Files.write(directory.resolve("m.csv"), "\uFEFFgröße,b\n1,2".toByteArray(charset))
            assertEquals(listOf(listOf("größe", "b"), listOf("1", "2")), rows(file))
        }
        val latin = Files.write(directory.resolve("l.csv"), "größe,b\n1,2".toByteArray(Charsets.ISO_8859_1))
        assertContains(refusal(latin), "KAIT-E232: The uploaded file cannot be read: its text is not UTF-8. Save it as \"CSV UTF-8\"")
        assertContains(refusal("a,\u0000b"), "neither a workbook nor a text")
        assertContains(refusal("a,b\n" + "1,2\n".repeat(50_000) + "\u0000"), "neither a workbook nor a text")
    }

    @Test
    fun `a broken quote is an error with its line and never swallows the file`() {
        assertContains(refusal("a,b\n1,\"open\n2,3\n"), "the quote opened in line 2 is never closed")
        assertContains(refusal("a,b\n\"x\"y,2\n"), "line 2 has text behind a closing quote")
        assertContains(refusal("a,b\n1,\"" + "x\n".repeat(60_000)), "more than 100000 characters")
    }

    @Test
    fun `columns are bounded`() {
        assertContains(refusal("a" + ",a".repeat(2_000)), "KAIT-E233")
        assertEquals(1, rows("a" + ",".repeat(5_000)).single().size)
    }

    @Test
    fun `a text is a number only when the number says all of it`() {
        fun number(text: String) = Cell.numberIn(text)?.toString()

        assertEquals(listOf("5", "-5", "0", "1.5", "2.0", "1.1", "1.2E-5", "100000.0"), listOf("5", " -5 ", "0", "1.5", "2.0", "1.10", "1.2e-5", "1E+05").map(::number).map { if (it == "100000") "100000.0" else it })
        listOf("007", "00501", "-01", "00", "01.5", "+49123", "12e5", "1,5", "12345678901234567890", "0.12345678901234567890", "1e+999", "1.0e-999", "NaN", "0x1p3", "1f", ".5", "5.", "", "-", "٣")
            .forEach { assertNull(number(it), it) }
    }
}
