package dev.ryvn.kait.release

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReleaseGuardGitTest {
    @TempDir
    lateinit var root: File

    private lateinit var origin: File
    private lateinit var checkout: File

    private fun run(directory: File, vararg command: String): String {
        val process = ProcessBuilder(command.toList()).directory(directory).redirectErrorStream(true).apply {
            environment()["GIT_CONFIG_GLOBAL"] = File(root, "empty.gitconfig").path
            environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(1, TimeUnit.MINUTES) && process.exitValue() == 0) { "${command.joinToString(" ")} failed:\n$output" }
        return output.trim()
    }

    private fun git(directory: File, vararg arguments: String): String =
        run(directory, "git", "-c", "user.name=Release Test", "-c", "user.email=release@example.invalid", "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false", *arguments)

    private fun commit(file: String, text: String) {
        File(checkout, file).writeText(text)
        git(checkout, "add", "--", file)
        git(checkout, "commit", "--quiet", "-m", "change $file")
    }

    @BeforeEach
    fun createRepositories() {
        val gitVersion = runCatching { ProcessBuilder("git", "--version").start().run { waitFor(); exitValue() } }.getOrNull()
        assumeTrue(gitVersion == 0, "git is not on the PATH, so the releaseGuard git steps are skipped; run this test once with git installed (RELEASING.md).")
        File(root, "empty.gitconfig").writeText("")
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
