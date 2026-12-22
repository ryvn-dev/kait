package dev.ryvn.kait.correctness

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class BoundedSuitesTest {
    private val root: Path = Path.of(System.getProperty("kait.repository") ?: error("kait.repository is not set; run through Gradle"))

    @Test
    fun `the committed suites pass the report checks`() {
        val outcome = generate(root)
        assertEquals(emptyList(), outcome.diagnostics)
        val report = outcome.markdown
        assertEquals(3, Regex("\\*\\*Checked within stated bounds\\.\\*\\*").findAll(report).count())
    }

    @Test
    fun `the tool suite keeps its assumptions, findings and mutants`() {
        val report = generate(root).markdown
        listOf("| A1 |", "| A2 |", "| F2 |", "| F3 |", "| Table |", "| M01a |", "| M21 |").forEach {
            assertTrue(it in report, "missing $it")
        }
        assertTrue("23 of 23 mutants caught" in report)
        assertTrue("Provenance: unverified" in report)
    }

    @Test
    fun `the durable step suite reports every property and mutant with input digests`() {
        val report = generate(root).markdown
        val start = report.indexOf("## Durable steps")
        val end = report.indexOf("\n## ", start + 1).let { if (it < 0) report.length else it }
        val durable = report.substring(start, end)
        (1..7).forEach { assertTrue("| D$it |" in durable, "missing D$it") }
        (1..9).forEach { assertTrue("| DM$it |" in durable, "missing DM$it") }
        assertTrue("9 of 9 mutants caught" in durable)
        assertTrue("model inputs matches the files in the repository" in durable)
    }

    @Test
    fun `the child run suite reports every property and mutant with input digests`() {
        val report = generate(root).markdown
        val start = report.indexOf("## One delegation of a root run")
        val end = report.indexOf("\n## ", start + 1).let { if (it < 0) report.length else it }
        val child = report.substring(start, end)
        (1..7).forEach { assertTrue("| C$it |" in child, "missing C$it") }
        (1..7).forEach { assertTrue("| CM$it |" in child, "missing CM$it") }
        assertTrue("7 of 7 mutants caught" in child)
        assertTrue("model inputs matches the files in the repository" in child)
    }
}
