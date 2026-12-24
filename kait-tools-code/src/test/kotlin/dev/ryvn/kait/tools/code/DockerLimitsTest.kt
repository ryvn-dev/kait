@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.io.path.fileSize
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.walk
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * Lists the processes above the program in `/work/out/which`, each with its command and where its descriptors lead, and
 * sets `chosen`: the top-most one below pid 1, unless its output is a file of the work directory; then pid 1.
 */
private val ABOVE = """
    import os
    def link(pid, fd=1):
        try:
            return os.readlink('/proc/%d/fd/%s' % (pid, fd))
        except OSError as e:
            return 'unreadable: %s' % e
    def all(pid):
        try:
            return ' '.join('%s=%s' % (fd, link(pid, fd)) for fd in sorted(os.listdir('/proc/%d/fd' % pid), key=int))
        except OSError as e:
            return 'unreadable: %s' % e
    def parent(pid):
        return int(open('/proc/%d/stat' % pid).read().rsplit(')', 1)[1].split()[1])
    above = [os.getppid()]
    while above[-1] > 1 and parent(above[-1]) > 0:
        above.append(parent(above[-1]))
    chosen = above[-2] if len(above) > 1 and not link(above[-2]).startswith('/work') else above[-1]
    with open('/work/out/which', 'w') as f:
        f.write('chosen %d\n' % chosen)
        for pid in above:
            f.write('%d %r %s\n' % (pid, open('/proc/%d/cmdline' % pid, 'rb').read()[:24], all(pid)))
""".trimIndent()

/** Leaves a file of 500 MB that takes no space, and ends with exit code 0. */
private const val HOLES = "with open('/work/out/holes', 'wb') as f:\n    f.truncate(500 * 1048576)"

/** What happens at each limit of a real container. */
internal class DockerLimitsTest : DockerTest() {
    @Test
    fun endlessProgramIsKilledAtTheLimitAndContainerIsGone() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that an endless program is killed at its time limit")
        val sandbox = bench.open(timeout = 2.seconds)

        val (outcome, took) = measureTimedValue {
            sandbox.outcome("print('printed before the loop', flush=True)\nwhile True:\n    pass")
        }

        observed(
            "endlessProgramIsKilledAtTheLimitAndContainerIsGone",
            "ended after $took; what it had printed came back: ${"printed before the loop" in outcome.text}",
        )
        assertTrue(outcome.failed, outcome.toString())
        assertContains(outcome.text, "stopped after 2 s", message = outcome.toString())
        assertTrue(took >= 2.seconds && took < 20.seconds, "The call took $took. $outcome")
        bench.assertNoContainerLeft(outcome)
    }

    @Test
    fun memoryHogIsKilledAndReportedAsMemory() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program over its memory limit is killed")

        val outcome = bench.open().outcome(
            """
            block = bytearray(200 * 1024 * 1024)
            for i in range(0, len(block), 4096):
                block[i] = 1
            print('touched 200 MB')
            """.trimIndent(),
        )

        assertTrue(outcome.failed, outcome.toString())
        assertFalse("touched 200 MB" in outcome.text, outcome.toString())
        assertContains(outcome.text, Regex("over [0-9,]+ (MB|bytes) of memory"), "The memory limit is not named. $outcome")
        bench.assertNoContainerLeft(outcome)
    }

    @Test
    fun forkBombEndsAtThePidsLimit() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a fork bomb ends at the limit on processes")
        val sandbox = bench.open(timeout = 3.seconds)

        val counted = sandbox.outcome(
            """
            import os, time
            children, error = 0, 0
            while children < 200:
                try:
                    if os.fork() == 0:
                        time.sleep(1)
                        os._exit(0)
                    children += 1
                except OSError as e:
                    error = e.errno
                    break
            for _ in range(children):
                os.wait()
            print('children=%d errno=%d' % (children, error))
            """.trimIndent(),
        )
        assertFalse(counted.failed, counted.toString())
        val (children, error) = checkNotNull(Regex("children=(\\d+) errno=(\\d+)").find(counted.text)) { "No count came back. $counted" }.destructured
        assertTrue(children.toInt() in 1 until DockerBench.PROCESSES, "The limit is ${DockerBench.PROCESSES} processes. $counted")
        assertEquals("11", error, "EAGAIN was expected. $counted")

        val bomb = async(Dispatchers.IO) {
            sandbox.outcome("import os\nwhile True:\n    try:\n        os.fork()\n    except OSError:\n        pass")
        }
        val container = bench.awaitProgram { if (bomb.isCompleted) "The call ended early." else "" }
        val top = DockerTestDaemon.docker("top", container.name)
        val outcome = bomb.await()

        observed("forkBombEndsAtThePidsLimit", "$children children, then errno $error; the endless one ended with: $outcome")
        assertTrue(top.stdout.trim().lines().size - 1 <= DockerBench.PROCESSES, "More processes than the limit ran: $top")
        assertTrue(outcome.failed, outcome.toString())
        bench.assertNoContainerLeft(outcome)
    }

    /** The tar of a full work directory comes back to a JVM with half as much heap; the peaks are printed and not compared. */
    @Test
    fun outputLargerThanTheJvmHeapComesBack() {
        DockerTestDaemon.assumeAvailable("the test that output larger than the heap comes back")
        DockerBench(directory.resolve("large"), atLeast = 256 * MEGABYTE).use { large ->
            fun ended(name: String, program: String): String {
                val child = large.child(program, timeout = 20.seconds, workSpace = 64 * MEGABYTE, options = listOf("-Xmx32m"))
                val outcome = child.awaitOutcome()
                observed("outputLargerThanTheJvmHeapComesBack", "$name with -Xmx32m: peak ${child.lines(DockerChildJvm.HEAP)} bytes; ${outcome.take(500)}")
                assertEquals(0, child.awaitExit(), child.text)
                assertFalse("OutOfMemoryError" in child.text, child.text)
                large.assertNoContainerLeft(outcome)
                return outcome
            }

            assertContains(ended("baseline", "print('x')"), "exit code 0")
            val printed = ended("print", "import sys\nfor _ in range(500):\n    sys.stdout.write('x' * 1048576)")
            assertSaysFull(printed, "Print less", bound = "64 MB")
            assertContains(ended("holes", HOLES), "sent back more than the 64 MB")
        }
    }

    /** A file whose length takes no space in the work directory, and all of it in the tar. */
    @Test
    fun fileWithHolesMeetsTheBoundOnWhatIsSentBack() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a file with holes meets the bound on what is sent back")

        val outcome = bench.open().outcome(HOLES)

        observed("fileWithHolesMeetsTheBoundOnWhatIsSentBack", outcome.text)
        assertTrue(outcome.failed, outcome.toString())
        assertContains(outcome.text, "sent back more than the 8 MB", message = outcome.toString())
        assertEquals(emptyList(), bench.results.listDirectoryEntries().map { it.name }, "Something of the run was kept. $outcome")
        bench.assertNoContainerLeft(outcome)
    }

    /**
     * The program first reports the processes above it and where their streams lead, then writes into the one that leads
     * out of the container. Skipped with what was seen when this daemon gives the program no such stream to open.
     */
    @Test
    fun programThatWritesIntoTheWrappersStreamMeetsTheSameBound() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program writing into the wrapper's own stream is stopped")
        val name = "programThatWritesIntoTheWrappersStreamMeetsTheSameBound"
        val sandbox = bench.open()
        var which = "nothing came back"

        val report = sandbox.outcome(
            "$ABOVE\nprint('reported')",
            onFile = { _, file -> if (file.name == "which") which = file.path.readText() },
        )
        observed(name, "which: $which; ${report.text.take(200)}")
        assertContains(which, "chosen ", message = report.toString())

        val outcome = sandbox.outcome(
            """
            |$ABOVE
            |try:
            |    stream = open('/proc/%d/fd/1' % chosen, 'wb', buffering=0)
            |except OSError as e:
            |    raise SystemExit('the stream cannot be opened: %s' % e)
            |for _ in range(500):
            |    stream.write(b'x' * 1048576)
            """.trimMargin(),
        )

        val stopped = "sent back more than the 8 MB" in outcome.text
        val unopened = "the stream cannot be opened" in outcome.text
        val how = if (stopped) "stopped at the bound" else if (unopened) "the stream could not be opened" else "neither"
        observed(name, "$how; ${outcome.text.take(300)}")
        bench.assertNoContainerLeft(outcome.text.take(300))
        assumeTrue(
            !unopened,
            "A program in a container of this daemon cannot open the stream that leads out (${outcome.text.take(300)}), so $name did not reach the bound.",
        )
        assertTrue(outcome.failed && stopped, "The program wrote somewhere else. which: $which\n${outcome.text.take(1_000)}")
    }

    private fun assertSaysFull(text: String, advice: String, bound: String = "8 MB") =
        listOf("The program filled its work directory: $bound", advice).forEach { assertContains(text, it) }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun fullWorkSpaceIsAnErrorInsideOnly() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a full work directory is an error inside the container only")
        val sandbox = bench.open()

        val caught = sandbox.outcome(
            """
            import os
            written, error = 0, 0
            f = open('/work/out/fill', 'wb', buffering=0)
            while error == 0 and written < 64 * 1048576:
                try:
                    written += f.write(b'x' * 65536)
                except OSError as e:
                    error = e.errno
            f.close()
            os.remove('/work/out/fill')
            print('written=%d errno=%d' % (written, error))
            """.trimIndent(),
        )
        assertFalse(caught.failed, caught.toString())
        val (written, error) = checkNotNull(Regex("written=(\\d+) errno=(\\d+)").find(caught.text)) { "No count came back. $caught" }.destructured
        assertEquals("28", error, "ENOSPC was expected. $caught")
        assertFalse("filled its work directory" in caught.text, "The program had removed what filled it. $caught")
        assertTrue(written.toLong() in 1..8 * MEGABYTE, "The work space is 8 MB. $caught")

        val left = sandbox.outcome("f = open('/work/out/fill', 'wb', buffering=0)\nwhile True:\n    f.write(b'x' * 65536)")
        observed("fullWorkSpaceIsAnErrorInsideOnly", "$written bytes, then errno $error; a program that leaves it full ended with: $left")
        assertTrue(left.failed, left.toString())
        assertSaysFull(left.text, "Write smaller or fewer files")
        assertFalse("printed nothing" in left.text, left.toString())

        val kept = bench.results.walk().filter { it.isRegularFile() }.sumOf { it.fileSize() }
        assertTrue(kept <= 16 * MEGABYTE, "$kept bytes are kept on this machine for runs of 8 MB each.")
        val next = sandbox.outcome("print('the next one works')")
        assertFalse(next.failed, next.toString())
        assertContains(next.text, "the next one works", message = next.toString())
        bench.assertNoContainerLeft(next)
    }

    /** Whether what is written there counts as memory is recorded only. */
    @Test
    fun tmpStopsAtSixteenMegabytes() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that /tmp takes 16 MB and no more")

        val outcome = bench.open().outcome(
            """
            import os
            def charged():
                try:
                    return open('/sys/fs/cgroup/memory.current').read().strip()
                except OSError as e:
                    return 'unknown (errno %d)' % e.errno
            before, written, error = charged(), 0, 0
            f = open('/tmp/fill', 'wb', buffering=0)
            while error == 0 and written < 32 * 1048576:
                try:
                    written += f.write(b'x' * 65536)
                except OSError as e:
                    error = e.errno
            f.close()
            print('written=%d errno=%d' % (written, error))
            print('memory charged before: %s, after: %s' % (before, charged()))
            """.trimIndent(),
        )

        observed("tmpStopsAtSixteenMegabytes", outcome.toString())
        assertFalse(outcome.failed, outcome.toString())
        val (written, error) = checkNotNull(Regex("written=(\\d+) errno=(\\d+)").find(outcome.text)) { "No count came back. $outcome" }.destructured
        assertEquals("28", error, "ENOSPC was expected. $outcome")
        assertTrue(written.toLong() in 15 * MEGABYTE..16 * MEGABYTE, "/tmp is asked for with 16 MB. $outcome")
        bench.assertNoContainerLeft(outcome)
    }

    /** Records which it is; both are within what the module promises. */
    @Test
    fun tmpfsIsChargedToTheMemoryLimitOrNot() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the observation whether the work directory counts as memory")

        val outcome = bench.open(workSpace = 128 * MEGABYTE).outcome(
            """
            import os
            written = 0
            try:
                with open('/work/fill', 'wb', buffering=0) as f:
                    while written < 100 * 1048576:
                        written += f.write(b'x' * 1048576)
            except OSError as e:
                print('stopped by errno=%d' % e.errno)
            os.remove('/work/fill')
            print('written=%d' % written)
            """.trimIndent(),
        )

        val charged = if ("written=${100 * MEGABYTE}" in outcome.text) "all of it was written, so not charged" else "not all of it was written, so charged unless the text says otherwise"
        observed("tmpfsIsChargedToTheMemoryLimitOrNot", "100 MB into a 128 MB work directory under a 64 MB memory limit: $charged; $outcome")
        bench.assertNoContainerLeft(outcome)
        val daemon = DockerTestDaemon.docker("info", "--format", "{{.ServerVersion}}")
        assertEquals(0, daemon.exit, "The daemon does not answer after the run. $daemon")
        val next = bench.open().outcome("print('the next one works')")
        assertFalse(next.failed, next.toString())
    }
}
