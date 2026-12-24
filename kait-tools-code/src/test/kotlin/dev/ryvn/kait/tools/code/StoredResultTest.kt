@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val PNG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10, 0, 1)

class StoredResultTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }

    private fun runs(): Int = fixture.docker.calls("start").size

    @Test
    fun sameProgramSameFilesReturnsStoredResultWithoutRunning() = runBlocking {
        val sheet = directory.resolve("sales.csv").apply { writeText("region,amount\nNorth,3\n") }
        val received = mutableListOf<CodeFile>()
        val sandbox = fixture.started()
        fixture.docker.answer("start", output("drawn\n", files = mapOf("chart.png" to PNG)))

        val first = sandbox.kit(listOf(sheet)) { _, file -> received += file }.run("draw()")

        assertEquals(1, runs())
        assertContains(first, "drawn")
        assertContains(first, "chart.png")
        fixture.docker.answer("start", output("drawn again\n"))
        assertEquals(first, sandbox.kit(listOf(sheet)) { _, file -> received += file }.run("draw()"))
        assertEquals(1, runs())

        fixture.docker.answerOnce("start", "ready\n")
        val restarted = fixture.open()
        fixture.docker.forget()
        assertEquals(first, restarted.kit(listOf(sheet)) { _, file -> received += file }.run("draw()"))
        assertEquals(emptyList(), fixture.docker.calls("create"))

        assertEquals(3, received.size)
        val chart = received.toSet().single()
        assertEquals("chart.png", chart.name)
        assertEquals("image/png", chart.mediaType)
        assertEquals(PNG.size.toLong(), chart.size)
        assertEquals("${fixture.storedKeys().single()}/chart.png", chart.id)
        assertEquals(PNG.toList(), Files.readAllBytes(chart.path).toList())
        assertEquals(chart.path, restarted.file(chart.id))
        listOf("", "chart.png", "../sales.csv", "${fixture.storedKeys().single()}/../../sales.csv", "${"0".repeat(64)}/chart.png").forEach {
            assertNull(restarted.file(it), it)
        }
    }

    @Test
    fun changedInputFileRunsAgain() = runBlocking {
        val sheet = directory.resolve("sales.csv").apply { writeText("1") }
        val kit = fixture.started().kit(listOf(sheet))

        kit.run("print(1)")
        kit.run("print(1)")
        assertEquals(1, runs())
        sheet.writeText("2")
        kit.run("print(1)")
        assertEquals(2, runs())
        kit.run("print(2)")
        assertEquals(3, runs())
        assertEquals(3, fixture.storedKeys().size)
    }

    @Test
    fun resultAppearsOnlyWhenComplete() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output("whole\n", files = mapOf("a.txt" to "a".toByteArray())), hang = true)
        val running = async(Dispatchers.IO) { sandbox.kit().run("print(1)") }
        withTimeout(10.seconds) { while (runs() == 0) if (running.isCompleted) running.await() else delay(20.milliseconds) }
        assertEquals(emptyList(), fixture.storedKeys())

        fixture.docker.release()

        assertContains(running.await(), "whole")
        val stored = fixture.results.resolve(fixture.storedKeys().single())
        assertTrue(stored.resolve("result.json").exists())
        assertContains(stored.resolve("result.json").readText(), "a.txt")

        fixture.docker.answer("start", output("partial").copyOf(700))
        val cut = assertFailsWith<ToolException> { sandbox.kit().run("print(2)") }
        assertContains(cut.message.orEmpty(), "without a result")
        assertContains(cut.message.orEmpty(), "leave so many running that nothing more can start")
        assertEquals(listOf(stored.fileName.toString()), fixture.storedKeys())
    }

    @Test
    fun failedDaemonCallIsNotStored() = runBlocking<Unit> {
        val sandbox = fixture.started()
        val lost = "error during connect: this error may indicate that the docker daemon is not running"
        listOf("create", "start").forEach { call ->
            fixture.ready()
            listOf(call, "inspect-state", "kill", "rm").forEach { fixture.docker.answer(it, stderr = lost, exit = 1) }
            if (call == "start") fixture.docker.answerOnce("start", stderr = lost, exit = 1)

            val failure = assertFailsWith<ToolException>(call) { sandbox.kit().run("print(1)") }

            assertContains(failure.message.orEmpty(), "sandbox is not available")
            assertFalse("docker" in failure.message.orEmpty(), failure.message)
            assertNotNull(failure.cause)
            assertEquals(emptyList(), fixture.storedKeys())
        }

        fixture.ready()
        fixture.docker.answerOnce("start", output("back\n").decodeToString())
        assertContains(sandbox.kit().run("print(1)"), "back")
    }

    @Test
    fun oldResultsAreRemoved() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(files = mapOf("a.txt" to "a".toByteArray())))
        sandbox.kit().run("print(1)")
        val key = fixture.storedKeys().single()
        val abandoned = fixture.results.resolve(".run-${fixture.clock.instant().epochSecond + 90}-aaaa").createDirectories()
        abandoned.resolve("stdout").writeText("half")

        fixture.clock.advance(59.minutes)
        val live = fixture.results.resolve(".run-${fixture.clock.instant().epochSecond + 90}-bbbb").createDirectories()
        assertNotNull(sandbox.file("$key/a.txt"))
        fixture.clock.advance(1.minutes + 1.seconds)
        assertNull(sandbox.file("$key/a.txt"))
        sandbox.kit().run("print(2)")

        assertFalse(key in fixture.storedKeys())
        assertFalse(abandoned.exists())
        assertTrue(live.exists())
        assertEquals(1, fixture.storedKeys().size)
    }

    @Test
    fun keepResultsDefaultsToOneHour() = runBlocking {
        listOf(59.minutes to 0, 61.minutes to 1).forEach { (age, expectedRuns) ->
            val fixture = CodeFixture(directory.resolve("age-$age"))
            val then = TestClock(Instant.now()).apply { advance(-age) }
            fixture.ready(stdout = "from this process\n")
            dockerWith(settings(fixture.results), fixture.cli(), then).kit().run(PROGRAM)
            fixture.ready(stdout = "from the other process\n")
            fixture.docker.forget()

            val other = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                PublicFactory::class.java.name, fixture.results.toString(),
            ).redirectErrorStream(true)
            other.environment()["PATH"] = "${fixture.docker.bin}:${System.getenv("PATH")}"
            val process = other.start()
            val printed = process.inputStream.readAllBytes().decodeToString()

            assertEquals(0, process.waitFor(), printed)
            assertEquals(expectedRuns, fixture.docker.calls("start").size - 1, "after $age: $printed")
            assertContains(printed, if (expectedRuns == 0) "from this process" else "from the other process")
        }
    }
}

private const val PROGRAM = "print('kept')"

/** Another process that uses `CodeSandbox.docker` with its defaults and the `docker` of its PATH. */
internal object PublicFactory {
    @JvmStatic
    fun main(args: Array<String>): Unit = runBlocking {
        CodeSandbox.docker(results = Path.of(args.single())).use { println(it.kit().run(PROGRAM)) }
    }
}
