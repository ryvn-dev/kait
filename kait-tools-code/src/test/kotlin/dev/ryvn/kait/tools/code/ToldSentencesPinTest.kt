@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val MB = 1024L * 1024

private fun fieldDescription(parameters: JsonObject, field: String): String =
    parameters.getValue("properties").jsonObject.getValue(field).jsonObject.getValue("description").jsonPrimitive.content

private suspend fun CodeSandbox.failure(program: String = "print(1)", files: List<Path> = emptyList()): String =
    assertFailsWith<ToolException> { kit(files).run(program) }.message.orEmpty()

class ToldSentencesPinTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }

    @Test
    fun codeFieldDescription() {
        assertEquals("The whole Python program.", fieldDescription(fixture.started().kit().tool.parameters, "code"))
    }

    @Test
    fun unavailableAndWithoutResult() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output("partial").copyOf(700))

        assertEquals(
            "KAIT-E104: The program ended without a result: what runs it in the sandbox could not finish. Do not kill other " +
                "processes, do not leave so many running that nothing more can start, and do not delete files outside /work/out.",
            sandbox.failure(),
        )

        sandbox.close()

        assertEquals(
            "KAIT-E104: The program was not finished: the sandbox is not available. Go on without it.",
            sandbox.failure("print(2)"),
        )
    }

    @Test
    fun inputRefusals() = runBlocking {
        val sandbox = fixture.started()
        val first = directory.resolve("first").createDirectories().resolve("sales.csv").apply { writeText("one") }
        val second = directory.resolve("second").createDirectories().resolve("sales.csv").apply { writeText("two") }
        val longName = directory.resolve("a".repeat(98)).apply { writeText("x") }

        assertEquals(
            "KAIT-E104: The program was not run: two files provided for it have the same name.",
            sandbox.failure(files = listOf(first, second)),
        )
        assertEquals(
            "KAIT-E104: The program was not run: something provided for it is not a file that can be read.",
            sandbox.failure(files = listOf(directory)),
        )
        assertEquals(
            "KAIT-E104: The program was not run: the name of a file provided for it is too long.",
            sandbox.failure(files = listOf(longName)),
        )
    }

    @Test
    fun inputChangedWhileItWasRead() = runBlocking {
        val sheet = directory.resolve("input.csv").apply { writeText("first") }
        val wrapper = directory.resolve("docker")
        wrapper.writeText(
            "#!/bin/sh\n" +
                "if [ \"\$1\" = create ]; then printf changed > '$sheet'; fi\n" +
                "exec '${fixture.docker.executable}' \"\$@\"\n",
        )
        assumeTrue(wrapper.toFile().setExecutable(true), "A script cannot be made executable here.")
        val sandbox = fixture.started(cli = DockerCli(listOf(wrapper.toString()), 10.seconds, 5.seconds))
        sheet.writeText("first")
        fixture.docker.forget()

        assertEquals(
            "KAIT-E104: The program has no result: a file provided for it changed while it was read. Run it again.",
            sandbox.failure(files = listOf(sheet)),
        )
    }

    @Test
    fun busySandbox() = runBlocking {
        val sandbox = fixture.started(
            settings(fixture.results, timeout = 1.seconds, maxConcurrent = 1),
            cli = fixture.cli(grace = 20.seconds),
        )
        fixture.docker.answer("start", output("first\n"), hang = true)
        val first = async(Dispatchers.IO) { sandbox.kit().run("print(1)") }
        withTimeout(10.seconds) {
            while (fixture.docker.calls("start").isEmpty()) if (first.isCompleted) first.await() else delay(20.milliseconds)
        }

        assertEquals(
            "KAIT-E104: The program was not run: the sandbox is busy, and no place was free within 1 s. Try again later.",
            sandbox.failure("print(2)"),
        )

        fixture.docker.release()
        assertEquals("The program ended with exit code 0.\nPrinted:\nfirst", first.await())
    }

    @Test
    fun outputFilesOverTheLimit() = runBlocking {
        val sandbox = fixture.started(settings(fixture.results, workSpace = MB))
        fixture.docker.flood(megabytes = 10)

        assertEquals(
            "KAIT-E104: The program was stopped: it sent back more than the 1 MB of files a run may have. A file with holes " +
                "counts at its full length, and every file, an empty one too, takes some space of its own. Write smaller or fewer files.",
            sandbox.failure(),
        )
    }

    @Test
    fun stoppedAtTheTimeLimit() = runBlocking {
        val sandbox = fixture.started(settings(fixture.results, timeout = 1.seconds), cli = fixture.cli(grace = 200.milliseconds))
        fixture.docker.answer("start", hang = true)

        assertEquals(
            "KAIT-E104: The program was stopped after 1 s, its time limit. Make it do less. It printed nothing.",
            sandbox.failure("while True: pass"),
        )
    }

    @Test
    fun stoppedOverTheMemoryLimit() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(exit = 137))
        fixture.docker.answer(
            "inspect-state",
            recorded("state").with("OOMKilled", JsonPrimitive(true)).with("ExitCode", JsonPrimitive(137)).toString(),
        )

        assertEquals(
            "KAIT-E104: The program was stopped: over 512 MB of memory. Make it hold less at once. " +
                "Files and printed output in the work directory count as memory too. It printed nothing.",
            sandbox.failure("hog()"),
        )
    }

    @Test
    fun resultTexts() = runBlocking {
        val sandbox = fixture.started()

        assertEquals("The program ended with exit code 0.\nPrinted:\ndone", sandbox.kit().run("print(1)"))

        fixture.docker.answer("start", output())
        assertEquals("The program ended with exit code 0. It printed nothing.", sandbox.kit().run("print(2)"))

        fixture.docker.answer("start", output("rows\n", "bad\n", exit = 3))
        assertEquals(
            "KAIT-E104: The program failed with exit code 3.\nPrinted:\nrows\nPrinted to stderr:\nbad",
            sandbox.failure("fail()"),
        )

        fixture.docker.answer(
            "start",
            output(files = mapOf(".hidden" to byteArrayOf(1), "below/more" to byteArrayOf(2))),
        )
        assertEquals(
            "The program ended with exit code 0. It printed nothing.\n" +
                "Left out of /work/out: 2. Only plain files directly in it are kept, at most 32, " +
                "each with a name of its own that does not start with a dot.",
            sandbox.kit().run("print(4)"),
        )

        fixture.docker.answer("start", output("done\n", full = true))
        assertEquals(
            "The program filled its work directory: 64 MB, shared by what it prints and every file in /work. " +
                "What it printed takes 5 bytes, and its files in /work/out take 0 bytes. What no longer fitted is missing. " +
                "Print less, or write smaller or fewer files.\n" +
                "The program ended with exit code 0.\nPrinted:\ndone",
            sandbox.kit().run("print(5)"),
        )

        fixture.docker.answer("start", output("done\n", files = mapOf("fill" to ByteArray(100)), full = true))
        assertEquals(
            "The program filled its work directory: 64 MB, shared by what it prints and every file in /work. " +
                "What it printed takes 5 bytes, and its files in /work/out take 100 bytes. What no longer fitted is missing. " +
                "Write smaller or fewer files, or print less.\n" +
                "The program ended with exit code 0.\nPrinted:\ndone\n" +
                "Files kept: fill (application/octet-stream, 100 bytes)",
            sandbox.kit().run("print(6)"),
        )

        fixture.docker.answer("start", output("x".repeat(2_000)))
        val cut = Kit(Unit) { codeTools(sandbox, maxCharacters = 1_000) }.run("print(7)")
        assertEquals(
            "The program ended with exit code 0.\nPrinted:\n" +
                "x".repeat(482) + "\n[... 1,037 characters left out ...]\n" + "x".repeat(481),
            cut,
        )
    }
}
