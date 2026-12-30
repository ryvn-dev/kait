package dev.ryvn.kait.release

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostgresRecordGitTest {
    @TempDir
    lateinit var root: File

    private lateinit var checkout: File
    private lateinit var started: File
    private lateinit var results: Map<String, File>
    private val stamp = "gradle/release-guard/commit.txt"

    private fun git(vararg arguments: String): String = gitForTest(root, checkout, *arguments)

    private fun commit(file: String, text: String) {
        File(checkout, file).apply { parentFile.mkdirs() }.writeText(text)
        git("add", "--", file)
        git("commit", "--quiet", "-m", "change $file")
    }

    private fun check(directory: File = checkout): GuardReport = runRecordCheck(directory, results.keys.toList())

    private fun start(directory: File = checkout, strict: Boolean = true) = startSuite(directory, started, databaseSet = true, strict = strict)

    private fun record(directory: File = checkout, strict: Boolean = true) = recordSuite(directory, started, results, strict)

    @BeforeEach
    fun createCheckout() {
        assumeGit(root)
        checkout = File(root, "checkout").apply { mkdirs() }
        started = File(root, "started.txt")
        val suites = File(root, "results").apply { mkdirs() }
        File(suites, "TEST-dev.ryvn.kait.PostgresTest.xml").writeText("""<testsuite name="PostgresTest" tests="7" skipped="0" failures="0" errors="0"/>""")
        results = mapOf("kait-store-jdbc" to suites)
        git("init", "--quiet", "--initial-branch=main")
        commit(".gitignore", "release-records/\n")
        commit(".gitattributes", "$stamp export-subst\n")
        commit(stamp, "\$Format:%H\$\n")
    }

    @Test
    fun aRunOnACleanCheckoutLeavesTheRecordThatTheUploadAccepts() {
        assertFalse(check().passed)
        assertTrue(start().passed)
        val report = record()
        assertTrue(report.passed, report.lines.joinToString("\n"))
        assertTrue(File(checkout, "release-records/${git("rev-parse", "HEAD")}.properties").isFile)
        assertTrue(check().passed, check().lines.joinToString("\n"))
    }

    @Test
    fun theNextCommitNeedsARecordOfItsOwn() {
        start()
        record()
        commit("README.md", "one more word\n")
        val report = check()
        assertFalse(report.passed)
        assertContains(report.lines.single(), git("rev-parse", "HEAD").take(12))
    }

    @Test
    fun aHeadThatMovedDuringTheTestsLeavesNoRecord() {
        start()
        commit("README.md", "committed while the tests ran\n")
        assertFalse(record().passed)
        assertFalse(check().passed)
    }

    @Test
    fun aTreeThatWasDirtyAtTheStartLeavesNoRecordAfterItWasCleaned() {
        val edited = File(checkout, "notes.txt").apply { writeText("not committed\n") }
        assertFalse(start().passed)
        assertTrue(start(strict = false).passed)
        edited.delete()
        assertFalse(record().passed)
        assertTrue(record(strict = false).passed)
        assertFalse(check().passed)
    }

    @Test
    fun withoutADatabaseTheSuiteStopsBeforeItsTests() {
        val report = startSuite(checkout, started, databaseSet = false, strict = true)
        assertFalse(report.passed)
        assertContains(report.lines.single(), "KAIT_TEST_POSTGRES_URL")
        assertTrue(startSuite(checkout, started, databaseSet = false, strict = false).passed)
    }

    @Test
    fun aRunThatLeavesTestsOutIsNotRecordedAsTheWholeSuite() {
        val narrowed = listOf("--tests")
        val refused = startSuite(checkout, started, databaseSet = true, strict = true, leftOut = narrowed)
        assertFalse(refused.passed)
        assertContains(refused.lines.single(), "--tests")
        assertTrue(startSuite(checkout, started, databaseSet = true, strict = false, leftOut = narrowed).passed)
        assertContains(record(strict = false).lines.single(), "--tests")
        assertFalse(check().passed)
    }

    @Test
    fun anArchiveNamesItsCommitAndItsRecordIsAcceptedInTheCheckout() {
        val head = git("rev-parse", "HEAD")
        git("archive", "--format=tar", "--output=${File(root, "commit.tar").path}", "HEAD")
        val archive = File(root, "archive").apply { mkdirs() }
        val tar = ProcessBuilder("tar", "-xf", File(root, "commit.tar").path, "-C", archive.path).inheritIO().start()
        assertTrue(tar.waitFor(1, TimeUnit.MINUTES) && tar.exitValue() == 0)
        assertEquals(head, sourcesIn(archive).commit)

        start(archive)
        assertTrue(record(archive).passed)
        assertFalse(check().passed)
        File(archive, "release-records/$head.properties").copyTo(File(checkout, "release-records/$head.properties"))
        assertTrue(check().passed, check().lines.joinToString("\n"))
    }

    @Test
    fun aCopyThatIsNeitherArchiveNorCheckoutHasNoCommit() {
        val inside = File(checkout, "build/copy").apply { mkdirs() }
        File(checkout, stamp).copyTo(File(inside, stamp))
        assertEquals(null, sourcesIn(inside).commit)
    }
}
