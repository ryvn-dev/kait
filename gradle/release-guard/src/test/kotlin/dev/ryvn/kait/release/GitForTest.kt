package dev.ryvn.kait.release

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit

/** Skips the test where git is not installed, and gives [root] the empty configuration that [gitForTest] uses. */
internal fun assumeGit(root: File) {
    val gitVersion = runCatching { ProcessBuilder("git", "--version").start().run { waitFor(); exitValue() } }.getOrNull()
    assumeTrue(gitVersion == 0, "git is not on the PATH, so the git steps of the release checks are skipped; run this test once with git installed (RELEASING.md).")
    File(root, "empty.gitconfig").writeText("")
}

internal fun gitForTest(root: File, directory: File, vararg arguments: String): String {
    val command = listOf(
        "git", "-c", "user.name=Release Test", "-c", "user.email=release@example.invalid", "-c", "commit.gpgsign=false", "-c", "tag.gpgsign=false",
    ) + arguments
    val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).apply {
        environment()["GIT_CONFIG_GLOBAL"] = File(root, "empty.gitconfig").path
        environment()["GIT_CONFIG_NOSYSTEM"] = "1"
    }.start()
    val output = process.inputStream.bufferedReader().readText()
    check(process.waitFor(1, TimeUnit.MINUTES) && process.exitValue() == 0) { "${command.joinToString(" ")} failed:\n$output" }
    return output.trim()
}
