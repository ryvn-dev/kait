package dev.ryvn.kait.tools.code

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The fixture itself: what it records and answers, and that its tar is one other programs read. */
class FakeDockerTest {
    @TempDir
    lateinit var directory: Path

    private fun run(command: List<String>, stdin: ByteArray = ByteArray(0)): Triple<Int, String, String> {
        val process = ProcessBuilder(command).start()
        process.outputStream.use { it.write(stdin) }
        val out = process.inputStream.readAllBytes().decodeToString()
        val err = process.errorStream.readAllBytes().decodeToString()
        return Triple(process.waitFor(), out, err)
    }

    @Test
    fun theFakeDockerRecordsItsCallsAndAnswersThem() {
        val docker = FakeDocker(directory)
        val command = docker.executable.toString()
        docker.answerOnce("start", "ready\n")
        docker.answer("start", "later", stderr = "note", exit = 3)
        docker.answer("inspect", "whole")
        docker.answer("inspect-state", "state")

        assertEquals(Triple(0, "ready\n", ""), run(listOf(command, "start", "--attach", "a b\n'c'", ""), "in\u0000put".toByteArray()))
        assertEquals(Triple(3, "later", "note"), run(listOf(command, "start")))
        assertEquals("whole", run(listOf(command, "inspect", "--format", "{{json .}}", "x")).second)
        assertEquals("state", run(listOf(command, "inspect", "--format", "{{json .State}}", "x")).second)
        assertEquals(99, run(listOf(command, "rm", "x")).first)

        assertEquals(listOf("start", "start", "inspect", "inspect-state", "rm"), docker.calls.map { it.name })
        assertEquals(listOf("start", "--attach", "a b\n'c'", ""), docker.calls.first().arguments)
        assertEquals("in\u0000put", docker.calls.first().stdin.decodeToString())
    }

    @Test
    fun aHangingAnswerWaitsForTheKill() {
        val docker = FakeDocker(directory)
        docker.answer("start", "end", hang = true)
        docker.answer("kill")
        val start = ProcessBuilder(docker.executable.toString(), "start").start().apply { outputStream.close() }
        try {
            assertEquals(false, start.waitFor(300, TimeUnit.MILLISECONDS))
            run(listOf(docker.executable.toString(), "kill", "x"))
            assertTrue(start.waitFor(10, TimeUnit.SECONDS))
        } finally {
            start.destroyForcibly()
        }
    }

    @Test
    fun theTarOfTheTestsReadsBack() {
        assertEquals(
            listOf(".kait/exit" to "007", ".kait/full" to "0", ".kait/stdout" to "a", ".kait/stderr" to "", "out/x.txt" to "file"),
            untar(output(stdout = "a", exit = 7, files = mapOf("x.txt" to "file".toByteArray()))),
        )
    }
}
