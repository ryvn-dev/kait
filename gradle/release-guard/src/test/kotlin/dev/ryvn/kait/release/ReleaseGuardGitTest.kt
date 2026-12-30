package dev.ryvn.kait.release

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleaseGuardGitTest {
    @TempDir
    lateinit var root: File

    private lateinit var origin: File
    private lateinit var checkout: File

    private fun git(directory: File, vararg arguments: String): String = gitForTest(root, directory, *arguments)

    private fun commit(file: String, text: String) {
        File(checkout, file).writeText(text)
        git(checkout, "add", "--", file)
        git(checkout, "commit", "--quiet", "-m", "change $file")
    }

    @BeforeEach
    fun createRepositories() {
        assumeGit(root)
        origin = File(root, "origin.git").apply { mkdirs() }
        git(origin, "init", "--quiet", "--bare", "--initial-branch=main")
        checkout = File(root, "checkout").apply { mkdirs() }
        git(checkout, "init", "--quiet", "--initial-branch=main")
        git(checkout, "remote", "add", "origin", origin.path)
        commit("build.gradle.kts", "version = \"0.1.0-alpha.1\"\n")
        git(checkout, "push", "--quiet", "origin", "main")
        git(origin, "tag", "v0.1.0-alpha.1", "main")
        commit("build.gradle.kts", "version = \"0.1.0-alpha.2\"\n")
        git(checkout, "push", "--quiet", "origin", "main")
    }

    @Test
    fun aCleanCheckoutOfOriginMainWithANewerVersionPrintsTheTagCommand() {
        val report = runReleaseGuard(checkout, "0.1.0-alpha.2")
        assertTrue(report.passed, report.lines.joinToString("\n"))
        assertEquals("git tag v0.1.0-alpha.2 ${git(checkout, "rev-parse", "HEAD")}", report.lines.last())
        assertTrue(report.lines.any { "newer than v0.1.0-alpha.1" in it }, report.lines.joinToString("\n"))
    }

    @Test
    fun aDirtyTreeIsRefused() {
        File(checkout, "build.gradle.kts").appendText("// edited\n")
        File(checkout, "notes.txt").writeText("untracked\n")
        val report = runReleaseGuard(checkout, "0.1.0-alpha.2")
        assertFalse(report.passed)
        val stop = report.lines.single { it.startsWith("[stop]") }
        assertTrue("M build.gradle.kts" in stop && "?? notes.txt" in stop, stop)
        assertFalse(report.lines.any { it.startsWith("git tag") })
    }

    @Test
    fun aHeadAheadOfOriginMainIsRefused() {
        commit("README.md", "not pushed\n")
        val report = runReleaseGuard(checkout, "0.1.0-alpha.2")
        assertFalse(report.passed)
        assertTrue(report.lines.any { it.startsWith("[stop]") && "is not origin/main" in it }, report.lines.joinToString("\n"))
    }

    @Test
    fun aHeadBehindOriginMainIsRefused() {
        val other = File(root, "other").apply { mkdirs() }
        git(other, "clone", "--quiet", origin.path, ".")
        File(other, "README.md").writeText("pushed by someone else\n")
        git(other, "add", "--", "README.md")
        git(other, "commit", "--quiet", "-m", "change README.md")
        git(other, "push", "--quiet", "origin", "main")
        val report = runReleaseGuard(checkout, "0.1.0-alpha.2")
        assertFalse(report.passed)
        assertTrue(report.lines.any { it.startsWith("[stop]") && "is not origin/main" in it }, report.lines.joinToString("\n"))
    }

    @Test
    fun aVersionNotNewerThanTheLatestTagOnOriginIsRefused() {
        git(origin, "tag", "v0.1.0-alpha.2", "main")
        val report = runReleaseGuard(checkout, "0.1.0-alpha.2")
        assertFalse(report.passed)
        assertTrue(report.lines.any { it.startsWith("[stop]") && "not newer than v0.1.0-alpha.2" in it }, report.lines.joinToString("\n"))
        assertFalse(runReleaseGuard(checkout, "0.1.0-alpha.1").passed)
    }
}
