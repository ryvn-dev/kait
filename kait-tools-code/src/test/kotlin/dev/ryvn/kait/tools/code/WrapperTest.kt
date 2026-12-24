package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The wrapper as this machine's own `sh`, `tar`, `timeout` and `python3` run it, in a directory in place of `/work`. No
 * container is involved, so this shows that the two tars and the exit code fit together, and nothing about isolation.
 */
class WrapperTest {
    @TempDir
    lateinit var directory: Path

    private fun run(program: String): ReturnedOutput {
        val missing = (NEEDED_COMMANDS + "sh").filter { command ->
            System.getenv("PATH").orEmpty().split(':').none { it.isNotEmpty() && Files.isExecutable(Path.of(it, command)) }
        }
        assumeTrue(missing.isEmpty(), "This machine has no $missing, so the wrapper was not run.")
        val work = Files.createTempDirectory(directory, "work")
        val sheet = directory.resolve("sales.csv").apply { writeText("North,3") }
        val process = ProcessBuilder("sh", "-c", WRAPPER.replace("cd /work", "cd '$work'"), "kait-code", "10")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { ProgramInput.of(program, listOf(sheet), 1_000_000).writeTo(it) }
        val sent = process.inputStream.readAllBytes()
        assertTrue(process.waitFor(20, TimeUnit.SECONDS))
        return readOutputTar(ByteArrayInputStream(sent), work.resolve("returned").createDirectories(), 10_000_000)
    }

    @Test
    fun wrapperAndTarReaderFitTogether() {
        val returned = run(
            """
            import os, sys
            print(open("in/sales.csv").read())
            print("warned", file=sys.stderr)
            open("out/chart.txt", "w").write("x" * 1000)
            open("out/" + "n" * 150, "w").write("a name over 100 bytes")
            os.symlink("elsewhere", "out/link")
            os.mkdir("out/below")
            sys.exit(7)
            """.trimIndent(),
        )

        assertTrue(returned.complete)
        assertEquals(7, returned.exitCode)
        assertEquals("North,3\n", returned.stdout)
        assertEquals("warned\n", returned.stderr)
        assertEquals(listOf("chart.txt" to "x".repeat(1000)), returned.files.map { it.name to it.path.readText() })
        assertEquals(2, returned.leftOut)
        assertFalse(returned.full)
    }

    /** /dev/full stands for a full file system: every write to it fails with ENOSPC. What a full tmpfs does is a D test's. */
    @Test
    fun writeThatFindsNoSpaceAfterTheProgramIsReportedAsFull() {
        assumeTrue(Files.exists(Path.of("/dev/full")), "This machine has no /dev/full, so the wrapper's probe was not run.")

        val returned = run("import os; os.symlink('/dev/full', '.kait/probe'); print('done')")

        assertTrue(returned.full)
        assertEquals(0, returned.exitCode)
        assertEquals("done\n", returned.stdout)
        assertTrue(returned.complete)
    }

    @Test
    fun programThatRemovesTheWrappersFilesHasNoExitCode() {
        assertEquals(null, run("import shutil; shutil.rmtree('.kait')").exitCode)
    }
}
