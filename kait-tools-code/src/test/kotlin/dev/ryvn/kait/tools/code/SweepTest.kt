@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class SweepTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { CodeFixture(directory).apply { ready() } }
    private val now by lazy { fixture.clock.instant().epochSecond }

    private fun id(letter: Char) = letter.toString().repeat(64)

    private fun listed(vararg containers: Pair<String, Any>) =
        fixture.docker.answer("ps", containers.joinToString("") { (id, deadline) -> "$id\t$deadline\n" })

    /** What was removed, without the container of the start check itself. */
    private fun removed(): List<List<String>> {
        val own = fixture.docker.calls("create").map { it.arguments[it.arguments.indexOf("--name") + 1] }
        return fixture.docker.calls("rm").map { it.arguments }.filter { it.last() !in own }
    }

    private fun removal(id: String) = listOf("rm", "--force", "--volumes", id)

    @Test
    fun sweepRemovesOnlyLabelledContainersPastDeadline() = runBlocking {
        listed(id('a') to now - 1, id('b') to now + 1, id('c') to "", id('d') to "soon", id('e') to now - 86_400)

        val sandbox = fixture.open()

        assertEquals(
            listOf(
                listOf(
                    "ps", "--all", "--no-trunc", "--filter", "label=dev.ryvn.kait.code=1",
                    "--format", "{{.ID}}\t{{.Label \"dev.ryvn.kait.code.deadline\"}}",
                ),
            ),
            fixture.docker.calls("ps").map { it.arguments },
        )
        assertEquals(listOf(removal(id('a')), removal(id('e'))), removed())

        fixture.docker.forget()
        listed(id('f') to now - 1)
        sandbox.kit().run("print(1)")
        assertEquals(emptyList(), fixture.docker.calls("ps"))
        fixture.clock.advance(1.minutes)
        sandbox.kit().run("print(2)")
        assertEquals(1, fixture.docker.calls("ps").size)
        assertEquals(listOf(removal(id('f'))), removed())
    }

    @Test
    fun sweepLeavesLiveRunOfAnotherProcess() {
        listed(id('a') to now, id('b') to now + 90)

        fixture.open()

        assertEquals(1, fixture.docker.calls("ps").size)
        assertEquals(emptyList(), removed())
        assertEquals(emptyList(), fixture.docker.calls("kill"))
    }

    @Test
    fun sweepTreatsRemovalInProgressAsDone() {
        listed(id('a') to now - 1, id('b') to now - 1)
        fixture.docker.answer("rm", stderr = "Error response from daemon: removal of container ${id('a')} is already in progress", exit = 1)

        fixture.open()

        assertEquals(listOf(removal(id('a')), removal(id('b'))), removed())
    }

    @Test
    fun sweepTreatsAContainerThatIsGoneAsDone() {
        listed(id('a') to now - 1, id('b') to now - 1)
        fixture.docker.answer("rm", stderr = "Error response from daemon: No such container: ${id('a')}")

        fixture.open()

        assertEquals(listOf(removal(id('a')), removal(id('b'))), removed())
    }
}
