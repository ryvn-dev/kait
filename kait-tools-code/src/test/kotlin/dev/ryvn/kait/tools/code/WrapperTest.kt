package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import org.opentest4j.TestAbortedException
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The wrapper as this machine's own `sh`, `tar`, `timeout` and `python3` run it, in a directory in place of `/work`. No
 * container is involved, so this shows that the two tars and the exit code fit together, and nothing about isolation.
 */
class WrapperTest {
    @TempDir
    lateinit var directory: Path

    /** The name in the header of each entry of the last tar the wrapper sent, the ones that only rename another left out. */
    private var sentNames: List<String> = emptyList()

    /** Skips the test on a machine that lacks a command the wrapper calls. */
    private fun assumeTheWrappersCommands() {
        val missing = (NEEDED_COMMANDS + "sh").filter { command ->
            System.getenv("PATH").orEmpty().split(':').none { it.isNotEmpty() && Files.isExecutable(Path.of(it, command)) }
        }
        assumeTrue(missing.isEmpty(), "This machine has no $missing, so the wrapper was not run.")
    }

    private fun run(program: String, tarFirst: Path? = null): ReturnedOutput {
        assumeTheWrappersCommands()
        val work = Files.createTempDirectory(directory, "work")
        val sheet = directory.resolve("sales.csv").apply { writeText("North,3") }
        val builder = ProcessBuilder("sh", "-c", WRAPPER.replace("cd /work", "cd '$work'"), "kait-code", "10")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
        // On macOS this asks tar not to send a `._` entry beside each file that has extended attributes.
        builder.environment()["COPYFILE_DISABLE"] = "1"
        if (tarFirst != null) builder.environment()["PATH"] = "$tarFirst:${System.getenv("PATH")}"
        val process = builder.start()
        process.outputStream.use { ProgramInput.of(program, listOf(sheet), 1_000_000).writeTo(it) }
        val sent = process.inputStream.readAllBytes()
        assertTrue(process.waitFor(20, TimeUnit.SECONDS))
        sentNames = tarNames(sent)
        return readOutputTar(ByteArrayInputStream(sent), work.resolve("returned").createDirectories(), 10_000_000)
    }

    @Test
    fun wrapperAndTarReaderFitTogether() = fitTogether()

    /** A stand-in for a tar that sends, beside each name it was given, an entry `._<name>` that nobody asked for. */
    @Test
    fun tarThatAddsEntriesOfItsOwnIsSkippedWithWhatItAdded() {
        assumeTheWrappersCommands()
        val real = System.getenv("PATH").orEmpty().split(':').map { Path.of(it, "tar") }.firstOrNull { Files.isExecutable(it) }
        assumeTrue(real != null, "This machine has no tar, so the wrapper was not run.")
        val bin = directory.resolve("bin").createDirectories()
        val script = bin.resolve("tar")
        script.writeText(
            """
            #!/bin/sh
            [ "${'$'}1" = "-cf" ] || exec "$real" "${'$'}@"
            shift 2
            for name in "${'$'}@"; do
                added="${'$'}(dirname "${'$'}name")/._${'$'}(basename "${'$'}name")"
                printf x >"${'$'}added"
                set -- "${'$'}@" "${'$'}added"
            done
            exec "$real" -cf - "${'$'}@"
            """.trimIndent() + "\n",
        )
        assumeTrue(script.toFile().setExecutable(true), "A script cannot be made executable here.")

        val skipped = assertFailsWith<TestAbortedException> { fitTogether(tarFirst = bin) }

        assertContains(skipped.message.orEmpty(), "._exit")
        assertContains(skipped.message.orEmpty(), "was not checked")
    }

    private fun fitTogether(tarFirst: Path? = null) {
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
            tarFirst,
        )

        assertTrue(returned.complete)
        assertEquals(7, returned.exitCode)
        assertEquals("North,3\n", returned.stdout)
        assertEquals("warned\n", returned.stderr)
        assertEquals(listOf("chart.txt" to "x".repeat(1000)), returned.files.map { it.name to it.path.readText() })
        // Four files of the wrapper, `out`, and the four things the program left in it.
        assumeTrue(
            sentNames.size == 9,
            "This machine's tar sent ${sentNames.size} entries where the tar of an image sends 9: $sentNames. The reader " +
                "counts each entry it does not keep, so how many it left out was not checked.",
        )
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
