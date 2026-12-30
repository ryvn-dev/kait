package dev.ryvn.kait.release

import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostgresRecordTest {
    @TempDir
    lateinit var root: File

    private val head = "9b4e4c29ec3c5b5db9c92f5e2f346a147add30fe"
    private val modules = listOf("kait-store-jdbc", "kait-ktor")

    private fun record(
        commit: String = head,
        tree: String = "clean",
        results: List<ModuleResults> = listOf(ModuleResults("kait-store-jdbc", 1169), ModuleResults("kait-ktor", 25)),
    ) = PostgresRecord(commit, tree, "2026-12-30T09:41:00Z", "21.0.9", results)

    private fun checkout(uncommitted: List<String> = emptyList()) = Sources(head, uncommitted, archive = false)

    private fun assertOneSentence(report: GuardReport, vararg parts: String) {
        assertFalse(report.passed)
        val stop = report.lines.single()
        assertTrue(stop.startsWith("[stop] "), stop)
        parts.forEach { assertContains(stop, it) }
        assertContains(stop, "./gradlew requirePostgresSuite")
    }

    private fun suite(module: String, name: String, tests: Int, skipped: Int = 0, failures: Int = 0): File {
        val directory = File(root, module).apply { mkdirs() }
        File(directory, "TEST-dev.ryvn.kait.$name.xml").writeText(
            """<testsuite name="dev.ryvn.kait.$name" tests="$tests" skipped="$skipped" failures="$failures" errors="0"></testsuite>""",
        )
        return directory
    }

    @Test
    fun aRecordOfHeadWithNoSkippedTestPasses() {
        val report = checkRecord(checkout(), modules, record())
        assertTrue(report.passed, report.lines.joinToString("\n"))
        assertContains(report.lines.single(), "1194 PostgreSQL tests ran on ${head.take(12)}, none skipped")
    }

    @Test
    fun aRecordMadeFromAnArchiveOfHeadPasses() {
        assertTrue(checkRecord(checkout(), modules, record(tree = "archive")).passed)
    }

    @Test
    fun withoutARecordTheUploadStopsWithOneSentenceThatNamesTheCommand() {
        assertOneSentence(checkRecord(checkout(), modules, null), head.take(12))
    }

    @Test
    fun aRecordOfAnotherCommitStops() {
        val other = "0".repeat(40)
        assertOneSentence(checkRecord(checkout(), modules, record(commit = other)), other.take(12))
    }

    @Test
    fun aDirtyTreeStopsWithARecordOfHeadToo() {
        assertOneSentence(checkRecord(checkout(listOf("M build.gradle.kts")), modules, record()), "M build.gradle.kts")
    }

    @Test
    fun aRecordOfATreeThatWasNotCleanStops() {
        assertOneSentence(checkRecord(checkout(), modules, record(tree = "dirty")), "dirty")
    }

    @Test
    fun aSkippedTestAModuleWithoutTestsAndAMissingModuleStop() {
        val whole = ModuleResults("kait-store-jdbc", 1169)
        assertOneSentence(checkRecord(checkout(), modules, record(results = listOf(whole, ModuleResults("kait-ktor", 25, skipped = 1)))), "kait-ktor")
        assertOneSentence(checkRecord(checkout(), modules, record(results = listOf(whole, ModuleResults("kait-ktor", 0)))), "kait-ktor")
        assertOneSentence(checkRecord(checkout(), modules, record(results = listOf(whole))), "kait-ktor")
    }

    @Test
    fun aCommitThatIsNotKnownStops() {
        assertOneSentence(checkRecord(Sources(null, emptyList(), archive = false), modules, record()), "commit")
    }

    @Test
    fun aRecordIsReadBackAsItWasWritten() {
        val written = record(tree = "archive")
        written.writeTo(root)
        val read = PostgresRecord.readFrom(root, head)
        assertEquals(written.text, read?.text)
        assertEquals(modules, read?.modules?.map { it.module })
        assertEquals(null, PostgresRecord.readFrom(root, "0".repeat(40)))
    }

    @Test
    fun aFileThatIsNoRecordCountsAsNone() {
        File(root, "$head.properties").writeText("commit=$head\nkait-ktor.tests=many\n")
        assertFalse(checkRecord(checkout(), modules, PostgresRecord.readFrom(root, head)).passed)
    }

    @Test
    fun onlyTheClassesNamedPostgresAreCounted() {
        suite("kait-ktor", "ktor.PostgresRoutesTest", tests = 20)
        suite("kait-ktor", "ktor.PostgresRaceTest", tests = 5)
        val directory = suite("kait-ktor", "ktor.RoutesTest", tests = 300, skipped = 4)
        val results = readResults("kait-ktor", directory)
        assertEquals(25, results.tests)
        assertEquals(0, results.skipped)
        assertEquals(null, results.problem)
    }

    @Test
    fun skippedFailedAndMissingResultsAreProblems() {
        assertContains(readResults("a", suite("a", "PostgresTest", tests = 3, skipped = 1)).problem.orEmpty(), "PostgresTest")
        assertContains(readResults("b", suite("b", "PostgresTest", tests = 3, failures = 1)).problem.orEmpty(), "failed")
        assertContains(readResults("c", File(root, "nothing")).problem.orEmpty(), "no PostgreSQL test results")
    }
}
