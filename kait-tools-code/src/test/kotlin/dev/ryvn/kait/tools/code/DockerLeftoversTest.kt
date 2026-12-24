@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** How a run ends when somebody stops it, or when the JVM that started it is gone. */
internal class DockerLeftoversTest : DockerTest() {
    private val endless = "import time\nwhile True:\n    time.sleep(1)"

    @Test
    fun stopRequestKillsAndRemovesTheContainer() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a stop request removes the container")
        val sandbox = bench.open(timeout = 60.seconds)
        val scripted = FakeModel.ofSteps(
            FakeStep.toolCall("run_python", buildJsonObject { put("code", endless) }),
            FakeStep.reply("never asked for"),
        )
        val agent = createAgent {
            model = scripted
            tools { codeTools(sandbox) }
        }

        val run = async(Dispatchers.IO) { agent.invoke("Run it.") }
        val container = withContext(Dispatchers.IO) { bench.awaitProgram { "Model requests so far: ${scripted.requests}" } }
        val took = measureTime { run.cancelAndJoin() }

        observed("stopRequestKillsAndRemovesTheContainer", "the stop took $took")
        assertTrue(run.isCancelled, "The run ended by itself.")
        bench.assertNoContainerLeft("the stop of ${container.name}")
        assertTrue(took < 20.seconds, "The stop took $took; the time limit of the run was 60 s.")
        assertEquals(emptyList(), bench.storedResults(), "A stopped run stored a result.")
        assertEquals(1, scripted.requests.size, "The model was asked again after the stop.")
    }

    @Test
    fun jvmKilledMidRunLeavesContainerThatNextStartRemoves() {
        DockerTestDaemon.assumeAvailable("the test that the next start removes the container of a killed JVM")
        val child = bench.child(endless)
        val container = bench.awaitProgram { child.text }

        child.kill()

        assertEquals(listOf(container.name), bench.containers().map { it.name }, "The killed JVM's container was expected to be left.")
        bench.open()
        assertEquals(listOf(container.name), bench.containers().map { it.name }, "A start removed a container before its deadline.")

        awaitDeadline(container)
        bench.open()
        bench.assertNoContainerLeft("a start past the deadline ${container.deadline}")
        assertEquals(emptyList(), bench.storedResults(), "A run nobody read has a stored result.")
    }

    @Test
    fun jvmKilledAfterRunReturnsStoredResultOnResume() {
        DockerTestDaemon.assumeAvailable("the test that a killed JVM's finished run is not run again")
        val program = """
            import random
            number = random.randrange(10**12)
            with open('/work/out/number.txt', 'w') as f:
                f.write(str(number))
            print('number=%d' % number)
        """.trimIndent()
        val first = bench.child(program, stay = true)
        val before = first.awaitOutcome()
        first.kill()
        assertContains(before, "number=", message = first.text)
        bench.assertNoContainerLeft(before)

        val second = bench.child(program)
        val after = second.awaitOutcome()

        // A second run would have drawn another number.
        assertEquals(before, after, "The program ran again.\n${second.text}")
        assertEquals(1, first.lines(DockerChildJvm.FILE).size, first.text)
        assertEquals(first.lines(DockerChildJvm.FILE), second.lines(DockerChildJvm.FILE), "onFile was not called again with the same file.")
        assertEquals(0, second.awaitExit(), second.text)
    }

    @Test
    fun inContainerTimeoutEndsRunWithoutAnyClient() {
        DockerTestDaemon.assumeAvailable("the test that a run ends without its JVM and its docker client")
        val child = bench.child(endless)
        val container = bench.awaitProgram { child.text }

        child.killWithClients()

        val ended = eventually("the end of ${container.name}", 20.seconds, { bench.containers().toString() }) {
            bench.containers().firstOrNull { it.name == container.name && !it.running }
        }
        val ran = ended.finishedAt.epochSecond - ended.startedAt.epochSecond
        observed("inContainerTimeoutEndsRunWithoutAnyClient", "the container ran $ran s with a limit of 5 s; $ended")
        assertTrue(ran in 4..10, "The container ran $ran s with a limit of 5 s, so something else ended it. $ended")
    }

    @Test
    fun programThatStopsTheWrapperIsStillKilledByTheSweep() = runBlocking<Unit> {
        DockerTestDaemon.assumeAvailable("the test that a program that stops the wrapper is removed all the same")
        val program = """
            import os, signal
            for name in os.listdir('/proc'):
                if name.isdigit() and int(name) not in (1, os.getpid()):
                    try:
                        os.kill(int(name), signal.SIGSTOP)
                    except ProcessLookupError:
                        pass
            while True:
                pass
        """.trimIndent()

        val outcome = bench.open(timeout = 2.seconds).outcome(program)
        assertTrue(outcome.failed, outcome.toString())
        assertContains(outcome.text, "stopped after 2 s", message = "The JVM's own limit was expected to end it. $outcome")
        bench.assertNoContainerLeft(outcome)

        // Other text, so the stored result of the first run is not its answer.
        val child = bench.child("$program\n# without a JVM", timeout = 2.seconds)
        val container = bench.awaitProgram { child.text }
        Thread.sleep(1_000)
        child.killWithClients()
        val limit = container.startedAt.epochSecond + 2 + 6
        while (Instant.now().epochSecond <= limit) Thread.sleep(200)
        val still = bench.containers()
        assertTrue(still.singleOrNull()?.running == true, "It was expected to run on past its limit, with the wrapper stopped: $still")

        awaitDeadline(container)
        bench.open()
        bench.assertNoContainerLeft("a start past the deadline ${container.deadline}")
    }
}
