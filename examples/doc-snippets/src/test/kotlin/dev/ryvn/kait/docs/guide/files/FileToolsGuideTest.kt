package dev.ryvn.kait.docs.guide.files

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunStatus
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
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.tools.files.FileChange
import dev.ryvn.kait.tools.files.fileTools
import dev.ryvn.kait.tools.files.fileWriteLanded
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

// region reader-agent
class Clerk(val folder: Path)

@OptIn(ExperimentalKaitApi::class)
fun readerAgent(model: ChatModel): Agent<Clerk> = createAgent<Clerk> {
    this.model = model
    tools { fileTools { clerk -> clerk.folder } }
}
// endregion

// region writer-agent
@OptIn(ExperimentalKaitApi::class)
fun writerAgent(model: ChatModel, store: ExecutionStore): Agent<Clerk> = createAgent<Clerk> {
    this.model = model
    executionStore = store
    tools {
        fileTools(
            allowWrite = { change, _ ->
                val fits = change.kind == FileChange.Kind.Create || change.kind == FileChange.Kind.Edit
                if (fits && change.path.startsWith("drafts/")) {
                    ToolDecision.Allow
                } else {
                    ToolDecision.Deny("Only drafts/ can be written, and no file is replaced as a whole.")
                }
            },
        ) { clerk -> clerk.folder }
    }
}
// endregion

// region settle-writes
@OptIn(ExperimentalKaitApi::class)
suspend fun settleFileWrites(store: ExecutionStore, folderOf: (TurnOwner?) -> Path) {
    for (write in store.openWrites()) {
        if (write.toolName !in setOf("file_write", "file_edit") || write.unknown.why == UnknownWhy.StillRunning) continue
        if (fileWriteLanded(folderOf(write.owner), write.unknown.key)) {
            store.reconcileCompleted(write.runId, write.step, "The file has the change.")
        } else {
            store.reconcileFailed(write.runId, write.step, "The file does not have the change.")
        }
    }
}
// endregion

/** The writer of one letter, whose turn goes on where it stopped. */
@OptIn(ExperimentalKaitApi::class)
private class Letters(private val store: ExecutionStore, private val agent: Agent<Clerk>, val folder: Path) {
    private val ann = TurnOwner("ann", tenant = "acme")

    val letter: Path = folder.resolve("drafts/letter.md")

    suspend fun write(): String {
        val clerk = Clerk(folder)
        val run = store.loadRun("r1")?.run ?: return agent.start("Write", runId = "r1", context = clerk, owner = ann).toString()
        return if (run.status == RunStatus.Finished) "written" else agent.resume("r1", clerk, ann).toString()
    }
}

@OptIn(ExperimentalKaitApi::class)
class FileToolsGuideTest {
    @TempDir
    lateinit var directory: Path

    private fun read(model: FakeModel): List<String> =
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    @Test
    fun `the reader finds a line and reads the file`() = runBlocking {
        Files.writeString(directory.resolve("lease.md"), "# Lease\nThe rent is 900.\n")
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("file_search", """{"pattern":"rent"}"""),
            FakeStep.toolCall("file_read", """{"path":"lease.md"}"""),
            FakeStep.reply("900."),
        )

        assertEquals("900.", readerAgent(model).invoke("What is the rent?", context = Clerk(directory)).text)

        assertEquals(
            listOf(
                "1 matching line, all there is.\n[\"lease.md\",2,\"The rent is 900.\"]",
                "2 lines, all there are.\n1\t# Lease\n2\tThe rent is 900.",
            ),
            read(model),
        )
    }

    @Test
    fun `the writer writes drafts and nothing else`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("file_write", """{"path":"drafts/letter.md","content":"Dear Ann,\n"}"""),
            FakeStep.toolCall("file_write", """{"path":"lease.md","content":"free"}"""),
            FakeStep.reply("Done."),
        )

        writerAgent(model, InMemoryExecutionStore()).start("Write", runId = "r1", context = Clerk(directory), owner = TurnOwner("ann", tenant = "acme"))

        val (written, denied) = read(model)
        assertEquals("Wrote \"drafts/letter.md\", a new file of 10 bytes.", written)
        assertContains(denied, "Only drafts/ can be written")
        assertEquals(listOf("drafts", "drafts/letter.md"), Files.walk(directory).use { all -> all.skip(1).map { "${directory.relativize(it)}" }.sorted().toList() })
    }

    @Test
    fun `an open write is settled by what the file shows`() = runBlocking {
        var rounds = 0
        val settledWithTheLetterThere = mutableSetOf<Boolean>()
        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { letters(directory.resolve("${++rounds}")).write() },
            restart = {
                val letters = letters(directory.resolve("$rounds"))
                if (store.openWrites().isNotEmpty()) settledWithTheLetterThere += Files.exists(letters.letter)
                settleFileWrites(store) { letters.folder }
                assertEquals(emptyList(), store.openWrites(), "every write is settled")
                letters.write()
            },
        ) { crash ->
            assertEquals(RunStatus.Finished, crash.storedAfterRestart?.run?.status, "$crash")
            val letter = directory.resolve("$rounds/drafts/letter.md")
            if (Files.exists(letter)) assertEquals("Dear Ann,\n", Files.readString(letter))
        }
        assertEquals(setOf(true, false), settledWithTheLetterThere, "some stops came after the move and some before it")
    }

    private fun CrashTest.Process.letters(folder: Path): Letters {
        val model = FakeModel.byRound(
            FakeStep.toolCall("file_write", """{"path":"drafts/letter.md","content":"Dear Ann,\n"}"""),
            FakeStep.reply("Done."),
        )
        return Letters(store, writerAgent(model, store), Files.createDirectories(folder))
    }
}
