@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * Tests for daemons set up in a particular way. They are skipped on any other daemon, with KAIT_TEST_DOCKER=required too:
 * that variable asks for a daemon, not for this kind of one.
 */
internal class DockerConditionsTest : DockerTest() {
    /** Another runtime's own memory and threads count towards the limits too. */
    override val bench: DockerBench by lazy { DockerBench(directory, atLeast = 256 * MEGABYTE, processes = 256) }

    private fun info(field: String): String {
        val answer = DockerTestDaemon.docker("info", "--format", "{{json .$field}}")
        assertEquals(0, answer.exit, answer.toString())
        return answer.stdout.trim()
    }

    @Test
    fun runsUnderRunscWhenRegistered() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test with the runsc runtime")
        val runtimes = info("Runtimes")
        assumeTrue("\"runsc\"" in runtimes, "The Docker daemon lists no runtime runsc, so the test with it was not run.")
        val sandbox = bench.open(timeout = 20.seconds, runtime = "runsc")

        val run = async(Dispatchers.IO) {
            sandbox.outcome("import time\nprint('kernel:', open('/proc/version').read().strip())\ntime.sleep(3)\nprint('it ran')")
        }
        val container = bench.awaitContainer { if (run.isCompleted) "The call ended early." else "" }
        val outcome = run.await()

        observed("runsUnderRunscWhenRegistered", outcome.toString())
        assertEquals("runsc", container.runtime, outcome.toString())
        assertFalse(outcome.failed, outcome.toString())
        assertContains(outcome.text, "it ran", message = outcome.toString())
        bench.assertNoContainerLeft(outcome)
    }

    @Test
    fun rootlessDaemonPassesTheStartCheck() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test with a rootless daemon")
        val options = info("SecurityOptions")
        assumeTrue(
            "name=rootless" in options || "name=userns" in options,
            "The Docker daemon is not rootless and maps no user namespace, so the test with one that does was not run.",
        )

        val outcome = bench.open(requireUserNamespace = true).outcome("print(open('/proc/self/uid_map').read())\nprint('it ran')")

        observed("rootlessDaemonPassesTheStartCheck", "$options; $outcome")
        assertFalse(outcome.failed, outcome.toString())
        assertContains(outcome.text, "it ran", message = outcome.toString())
        bench.assertNoContainerLeft(outcome)
    }
}
