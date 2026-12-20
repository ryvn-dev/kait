package dev.ryvn.kait.examples

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals

class BenchmarkColdTest {

    @Test
    fun `cold mode builds the tool agent on FakeModel and runs one turn`() {
        val original = System.out
        val captured = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(captured, true, Charsets.UTF_8.name()))
            main(arrayOf("cold"))
        } finally {
            System.setOut(original)
        }

        assertEquals("It is sunny in Taipei.", captured.toString(Charsets.UTF_8.name()).trim())
    }
}
