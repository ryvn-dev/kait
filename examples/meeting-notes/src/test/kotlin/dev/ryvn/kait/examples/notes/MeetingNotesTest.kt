package dev.ryvn.kait.examples.notes

import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class MeetingNotesTest {
    @TempDir
    lateinit var directory: Path

    private fun folderOf(team: String): Path = Files.createDirectories(directory.resolve(team)).withFirstNotes()

    @Test
    fun `the decision of a meeting is added to the list of decisions`() = runBlocking {
        val folder = folderOf("hall")

        val answer = notesAgent(scriptedModel()).invoke("Add what we agreed on Tuesday.", context = Member("ann", folder))

        assertEquals("I added Tuesday's decision: Ann orders the chairs.", answer.text)
        assertEquals(
            "# Decisions\n\n- Monday: we rent the hall.\n- Tuesday: Ann orders the chairs.\n",
            folder.resolve("decisions.md").readText(),
        )
    }

    @Test
    fun `what is no note is not written and a note is not replaced as a whole`() = runBlocking {
        val folder = folderOf("hall")
        val before = folder.resolve("decisions.md").readText()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("file_write", """{"path":"run.sh","content":"echo"}"""),
            FakeStep.toolCall("file_write", """{"path":"decisions.md","content":"","overwrite":true}"""),
            FakeStep.reply("I could not."),
        )

        notesAgent(model).invoke("Clean up", context = Member("ann", folder))

        val read = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text }
        assertContains(read.first(), "only Markdown files can be written here")
        assertContains(read.last(), "notes are edited, not replaced as a whole")
        assertFalse(folder.resolve("run.sh").exists())
        assertEquals(before, folder.resolve("decisions.md").readText())
    }

    @Test
    fun `each team has its own notes`() = runBlocking {
        val others = folderOf("others").resolve("decisions.md").also { Files.writeString(it, "# Decisions\n\n- secret\n") }
        val model = FakeModel.ofSteps(FakeStep.toolCall("file_search", """{"pattern":"secret"}"""), FakeStep.reply("Nothing."))

        notesAgent(model).invoke("Any secrets?", context = Member("ann", folderOf("hall")))

        assertEquals("0 matching lines.", model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertContains(others.readText(), "secret")
    }
}
