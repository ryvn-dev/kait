@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.desk.BookingDesk
import dev.ryvn.kait.test.desk.DeletingDesk
import dev.ryvn.kait.test.desk.newDatabase
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a found counterexample is thrown as, and the file in the build folder that has its report. */
class CounterexampleFileTest {
    @TempDir
    lateinit var root: Path

    private fun test(method: String = "cancels") = ThisTest("DeskTest", method, root, gradleRunsIt = false)

    private fun project(buildFile: String = "build.gradle.kts", output: String = "build"): Path {
        root.resolve(buildFile).createFile()
        return root.resolve(output).createDirectories()
    }

    private suspend fun search(right: Boolean, ci: Boolean = false) = verifyEffectsIn(
        app = { stopping(kept { newDatabase() }).let { if (right) BookingDesk(it)::cancel else DeletingDesk(it)::cancel } },
        print = {}, replayVariable = null, keeping = Keeping(ci, reason = null),
    ) { call("cancel") { cancel -> cancel("b1") } }

    // ---- What is thrown ----

    @Test
    fun `a counterexample is thrown as an error that is named for it and a search that cannot be made is not`() = runTest {
        val found = assertFailsWith<AssertionError> { search(right = false) }
        assertEquals("dev.ryvn.kait.test.RuleBrokenByCounterexampleError", found.javaClass.name)
        assertTrue(found.message.orEmpty().startsWith("verifyEffects found a counterexample. Broken rule: "), found.message)
        assertTrue(found.cause is NoSuchElementException, "${found.cause}")
        val unusable = assertFailsWith<AssertionError> { verifyEffects(app = { BookingDesk(newDatabase()) }) { call("cancel") { it.cancel("b1") } } }
        assertContains(unusable.message.orEmpty(), "verifyEffects cannot search: ")
        assertEquals(AssertionError::class.java, unusable.javaClass)
    }

    // ---- The file ----

    @Test
    fun `the report of a search is in the build folder under the name of the test`() = runTest {
        val file = Path.of("build/kait/counterexamples").toAbsolutePath().resolve(ThisTest.here().fileName + ".txt")
        assertEquals("CounterexampleFileTest.the-report-of-a-search-is-in-the-build-folder-under-the-name-of-the-test.txt", "${file.fileName}")
        val report = assertFailsWith<AssertionError> { search(right = false) }.message.orEmpty()
        assertEquals("Broken rule: A stop changes nothing that a caller is told\n\n$report\n", file.readText())

        search(right = true)
        assertTrue(file.exists(), "a second search of the same run keeps what the first one found")
    }

    @Test
    fun `the file begins with the rule in one line and goes to the folder of the build`() {
        val output = project("pom.xml", "target")
        val error = CounterexampleFile(test(), ci = false).error("a guest\n  asks once", "the report\nof two lines")
        assertEquals("the report\nof two lines", error.message)
        assertEquals("Broken rule: a guest asks once\n\nthe report\nof two lines\n", output.resolve("kait/counterexamples/DeskTest.cancels.txt").readText())
        assertEquals(1, output.resolve("kait/counterexamples").listDirectoryEntries().size)
    }

    @Test
    fun `a file that cannot be written hides nothing and is said in one sentence`() {
        project().resolve("kait").writeText("a file where the folder should be")
        val file = CounterexampleFile(test(), ci = false).also { it.forgetEarlierRun() }
        val cause = IllegalStateException("no booking")
        val error = file.error("a rule", "the whole report\nof a search", cause)
        val lines = error.message.orEmpty().lines()
        assertEquals(listOf("the whole report", "of a search"), lines.dropLast(1))
        assertTrue(lines.last().startsWith("This report could not be written to a file in the build folder: "), lines.last())
        assertEquals(cause, error.cause)
    }

    @Test
    fun `nothing is written where CI is set or no build is known`() {
        assertEquals("the report", CounterexampleFile(test(), ci = false).error("a rule", "the report").message)
        assertEquals(emptyList(), root.listDirectoryEntries())
        val output = project()
        assertEquals("the report", CounterexampleFile(test(), ci = true).error("a rule", "the report").message)
        assertEquals(emptyList(), output.listDirectoryEntries())
    }

    @Test
    fun `a search that finds a counterexample where CI is set writes no file`() = runTest {
        val file = Path.of("build/kait/counterexamples").toAbsolutePath().resolve(ThisTest.here().fileName + ".txt")
        file.deleteIfExists()
        assertFailsWith<RuleBrokenByCounterexampleError> { search(right = false, ci = true) }
        assertFalse(file.exists())
    }

    @Test
    fun `a new search deletes what an earlier run left for the same test and no other file`() {
        val folder = project().resolve("kait/counterexamples").createDirectories()
        val (mine, other) = listOf("cancels", "looks").map { folder.resolve("DeskTest.$it.txt").also { file -> file.writeText("from an earlier run") } }
        CounterexampleFile(test(), ci = false).forgetEarlierRun()
        assertFalse(mine.exists())
        assertTrue(other.exists())
        CounterexampleFile(test(), ci = false).error("a rule", "the report")
        CounterexampleFile(test(), ci = false).forgetEarlierRun()
        assertTrue(mine.exists(), "it is of this run")
    }
}
