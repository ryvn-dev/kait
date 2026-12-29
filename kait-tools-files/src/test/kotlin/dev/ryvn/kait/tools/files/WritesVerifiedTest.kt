@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.openWrites
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A turn that writes a file, searched under stops, lost answers and a model that asks once more. */
class WritesVerifiedTest {
    @TempDir
    lateinit var directory: Path

    /** Keeps the list that a turn changes, and settles a change it does not know the end of by what the file shows. */
    private class ShoppingList(private val store: ExecutionStore, private val folder: Path, private val root: Path, tool: String, arguments: String) {
        private val owner = TurnOwner(principal = "ann", tenant = "acme")

        private val agent = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall(tool, arguments), FakeStep.reply("It is on the list."))
            executionStore = store
            tools { fileTools(allowWrite = { _, _ -> ToolDecision.Allow }) { root } }
        }

        suspend fun change(): String {
            val run = store.loadRun(RUN)
            return try {
                (if (run == null) agent.start("Put plums on the list", runId = RUN, owner = owner) else agent.resume(RUN, owner)).toString()
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.RunFinished) "finished" else throw e
            }
        }

        suspend fun recover() {
            for (write in store.openWrites()) {
                if (write.unknown.why == UnknownWhy.StillRunning) continue
                if (fileWriteLanded(root, write.unknown.key)) {
                    store.reconcileCompleted(write.runId, write.step, "The file has the change.")
                } else {
                    store.reconcileFailed(write.runId, write.step, "The file does not have the change.")
                }
            }
        }

        fun text(): String? = folder.resolve(LIST).takeIf { it.exists() }?.readText()

        private companion object {
            const val RUN = "r1"
        }
    }

    private suspend fun search(tool: String, arguments: String, before: String?, after: String) {
        var histories = 0
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = {
                val folder = kept { directory.resolve("${histories++}").also { if (before == null) Files.createDirectory(it) else it.text(LIST, before) } }
                val disk = Disk(moving = { move -> system.actBlocking("change of $LIST") { move() } })
                ShoppingList(store, folder, disk.on(folder), tool, arguments)
            },
            // Every fault alone and some in twos: the disk is real, so the search runs in real time.
            budget = 40,
        ) {
            call("change") { it.change() }
            recover { it.recover() }
            invariant("the list is as it was or has the change once") { assertTrue(it.text() == before || it.text() == after, "${it.text()}") }
        }
        assertTrue(histories > 10, "$histories histories")
    }

    @Test
    fun `an edit that puts in a line takes effect once whatever stops it`() = runBlocking {
        search(
            "file_edit",
            """{"path":"$LIST","oldText":"apples\n","newText":"apples\nplums\n"}""",
            before = "apples\npears\n",
            after = "apples\nplums\npears\n",
        )
    }

    @Test
    fun `a new file is written once whatever stops it`() = runBlocking {
        search("file_write", """{"path":"$LIST","content":"plums\n"}""", before = null, after = "plums\n")
    }

    private companion object {
        const val LIST = "list.txt"
    }
}
