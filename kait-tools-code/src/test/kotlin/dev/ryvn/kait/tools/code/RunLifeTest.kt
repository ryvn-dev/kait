@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A run from its place in the queue to the removal of its container. */
class RunLifeTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory) }

    /** Starts [program] and returns once its container was started. */
    private suspend fun CoroutineScope.running(sandbox: CodeSandbox, program: String): Deferred<String> {
        val before = fixture.docker.calls("start").size
        val run = async(Dispatchers.IO) { sandbox.kit().run(program) }
        withTimeout(10.seconds) {
            while (fixture.docker.calls("start").size == before) if (run.isCompleted) run.await() else delay(20.milliseconds)
        }
        return run
    }

    private fun assertKilledAndRemoved() {
        val create = fixture.docker.calls("create").single().arguments
        val name = create[create.indexOf("--name") + 1]
        val ending = fixture.docker.calls.map { it.arguments }.filter { it.first() in setOf("kill", "rm") }
        assertEquals(listOf(listOf("kill", name), listOf("rm", "--force", "--volumes", name)), ending.distinct())
        assertEquals(emptyList(), fixture.results.listDirectoryEntries().map { it.name })
    }

    @Test
    fun busySandboxIsAnErrorResultAfterTheTimeLimit() = runBlocking {
        val settings = settings(fixture.results, timeout = 1.seconds, maxConcurrent = 1)
        val sandbox = fixture.started(settings, cli = fixture.cli(grace = 20.seconds))
        fixture.docker.answer("start", output("first\n"), hang = true)
        val first = running(sandbox, "print(1)")

        val busy = assertFailsWith<ToolException> { sandbox.kit().run("print(2)") }

        assertContains(busy.message.orEmpty(), "the sandbox is busy")
        assertEquals(1, fixture.docker.calls("create").size)
        fixture.docker.release()
        assertContains(first.await(), "first")
        assertContains(sandbox.kit().run("print(3)"), "first")
    }

    @Test
    fun stopRequestKillsRemovesAndStoresNothing() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output("whole\n"), hang = true)
        val run = running(sandbox, "print(1)")

        run.cancelAndJoin()

        assertTrue(run.isCancelled)
        assertKilledAndRemoved()
    }

    @Test
    fun closeKillsAndRemovesWhatStillRuns() = runBlocking<Unit> {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output("whole\n"), hang = true)
        supervisorScope {
            val run = running(sandbox, "print(1)")

            sandbox.close()

            assertContains(assertFailsWith<ToolException> { run.await() }.message.orEmpty(), "sandbox is not available")
        }
        assertKilledAndRemoved()
        fixture.docker.forget()
        assertContains(assertFailsWith<ToolException> { sandbox.kit().run("print(2)") }.message.orEmpty(), "sandbox is not available")
        sandbox.close()
        assertEquals(emptyList(), fixture.docker.calls.map { it.name })
    }

    @Test
    fun onFileThatThrewIsCalledAgainWithTheSameId() = runBlocking {
        val sandbox = fixture.started()
        fixture.docker.answer("start", output(files = mapOf("a.txt" to "a".toByteArray(), "b.txt" to "b".toByteArray())))
        val ids = mutableListOf<String>()
        val refused = sandbox.kit { _, file ->
            ids += file.id
            error("the upload failed")
        }

        assertEquals("the upload failed", assertFailsWith<IllegalStateException> { refused.run("draw()") }.message)
        assertEquals(1, fixture.storedKeys().size)
        sandbox.kit { _, file -> ids += file.id }.run("draw()")

        val key = fixture.storedKeys().single()
        assertEquals(listOf("$key/a.txt", "$key/a.txt", "$key/b.txt"), ids)
        assertEquals(1, fixture.docker.calls("start").size)
    }

    @Test
    fun outputOverTheLimitIsReadNoFurtherAndTheContainerKilled() = runBlocking {
        val sandbox = fixture.started(settings(fixture.results, workSpace = 1024L * 1024))
        fixture.docker.flood(megabytes = 200)

        val over = assertFailsWith<ToolException> { sandbox.kit().run("print(1)") }

        assertEquals(
            "The program was stopped: it sent back more than the 1 MB of files a run may have. A file with holes counts at its full " +
                "length, and every file, an empty one too, takes some space of its own. Write smaller or fewer files.",
            over.message.orEmpty().substringAfter(": "),
        )
        assertTrue(fixture.docker.flooded in 1..4, "${fixture.docker.flooded} MB were read")
        assertKilledAndRemoved()
    }

    /** 40 MB come back to a JVM whose heap ends at 32 MB. */
    @Test
    fun whatComesBackIsNotHeldInMemory() {
        val settings = settings(fixture.results, processes = DockerBench.PROCESSES, memory = 256 * MEGABYTE)
        val half = (20 * MEGABYTE).toInt()
        fixture.ready(settings)
        fixture.docker.answer("start", output("x".repeat(half), files = mapOf("half" to ByteArray(half))))

        val child = childJvm(
            directory, "print(1)", fixture.results, settings.memory, settings.workSpace, options = listOf("-Xmx32m"), path = fixture.docker.bin,
        )
        try {
            assertContains(child.awaitOutcome(), "half (application/octet-stream, 20,971,520 bytes)")
            assertEquals(0, child.awaitExit(), child.text)
            assertFalse("OutOfMemoryError" in child.text)
        } finally {
            child.kill()
        }
    }

    @Test
    fun outputOfAProgramStoppedInsideAtItsLimitIsReturnedAndStored() = runBlocking {
        val sandbox = fixture.started(settings(fixture.results, timeout = 1.seconds), cli = fixture.cli(grace = 20.seconds))
        fixture.docker.answer("start", output("so far\n", exit = 137), hang = true)
        val run = async(Dispatchers.IO) { runCatching { sandbox.kit().run("loop()") } }
        delay(1_300.milliseconds)
        fixture.docker.release()

        val stopped = run.await().exceptionOrNull() as ToolException

        assertContains(stopped.message.orEmpty(), "stopped after 1 s")
        assertContains(stopped.message.orEmpty(), "so far")
        assertEquals(1, fixture.storedKeys().size)
        assertEquals(emptyList(), fixture.docker.calls("kill"))

        fixture.docker.answer("start", output(exit = 137))
        val early = assertFailsWith<ToolException> { sandbox.kit().run("os.kill(0, 9)") }
        assertFalse("stopped after" in early.message.orEmpty())
        assertContains(early.message.orEmpty(), "exit code 137")
    }
}
