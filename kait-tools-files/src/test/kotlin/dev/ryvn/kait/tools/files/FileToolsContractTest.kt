@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class FileToolsContractTest {
    private fun registered(namePrefix: String = "file_", allowWrite: (suspend (FileChange, Unit) -> ToolDecision)? = null): List<Tool> =
        ToolsBuilder<Unit>().apply { fileTools(namePrefix = namePrefix, allowWrite = allowWrite) { error("no call is made") } }.build()

    @Test
    fun `the card of the file tools`() = assertEquals(
        """
            Tools of kait-tools-files

            file_list, file_read, file_search: read
            - Stored step: no, except for a call made with callAfterApproval. A readStep or durableStep stores what its block returns, not the call.
            - On resume: the call runs again, unless the turn had saved its result.
            - In the block of a readStep: runs again whenever the block does, until the step has a stored end.
            - Run record: that a read was called and how it ended. Never the tool's name, arguments or result.

            file_write, file_edit: write
            - Stored step: yes in a turn (start, resume, streamTurn) and with callAfterApproval, its start before the handler runs and its end after. No with invoke, stream or a run scope's tools port.
            - On resume, a call with a stored end: gives that result and does not run again.
            - On resume, a call that started and has no stored end: does not run again, and the turn does not complete until you reconcile the call (KAIT-E126).
            - In the block of a readStep: refused with KAIT-E146 before its allow check, since the block may run again.
            - Repeated call: the handler gets an idempotency key derived from the call. The system it writes to has to drop the repeat.
            - Run record: that a write was called and how it ended. Never its arguments, result or idempotency key, and the tool's name only for a write of a child agent.

            Guaranteed by the module (its own word, not checked by Kait):
            - The application picks the folder on every call, from the run's context. The model cannot name one.
            - A path that is absolute or has .. in it is refused before the application is asked for the folder.
            - A path that a link leads out of the folder is refused. A list shows each link or says how many its glob left out, a search says how many it met, and neither goes through a link that it meets, only through one that the path names and that stays in the folder.
            - Nothing is left out silently: an answer says when more follows and how to ask for it, when a line is cut and how to see another part of it, and how many files and folders it could not read.
            - A file that is not UTF-8 text is an error of a read, never a text with signs in place of what it could not read.
            - Once the application gave the folder, a list, a read and a search end within the timeout, also when the disk or a regular expression does not.
            - No answer and no error the model reads has the path of the folder on the host.
            - No write runs before the application's check allowed that path and that text.
            - No write goes through a link, also not through one that stays in the folder.
            - A file that is there is replaced as a whole only when the call says overwrite, and an edit changes the one place that has its old text.
            - A file has its old text or its new one, wherever the process stops. A file system that cannot replace a file in one step is refused.
            - A write that the file shows already writes nothing, so an edit asked again is made once, also one that puts in a line and keeps the lines around it.
            - Two calls of these tools for one file, in one process, do not lose each other's change.
            - An error that says "Nothing was written" is true. A move that fails leaves the outcome unknown (KAIT-E123), and fileWriteLanded says whether the file shows the write.

            Not guaranteed:
            - Which files a user may see: the model can read every file of the folder it gets.
            - That a text is safe to follow: a file can hold instructions for the model.
            - The folder's border against another program that puts a link there while a call runs.
            - The same lines over several calls when the file changes in between.
            - That a regular expression uses no processor after its call ended.
            - The change of another process that writes the same file at the same moment.
            - That the file is still as the model read it: an edit asks only that its old text is there once.
            - That an edit asked again is recognised after something else changed the same lines.
            - That a write ends within the timeout on a disk that does not answer, or is still there after a loss of power.
            - The owner and the hard links of a file that is replaced.
        """.trimIndent(),
        fileToolsContract(writes = true).card(registered { _, _ -> ToolDecision.Allow }),
    )

    @Test
    fun `without a check the card says nothing of writes`() {
        val card = fileToolsContract().card(registered())
        assertContains(card, "file_list, file_read, file_search: read\n")
        assertFalse("file_write" in card || "an edit" in card || "KAIT-E123" in card, card)
        assertFailsWith<IllegalArgumentException> { fileToolsContract().card(registered { _, _ -> ToolDecision.Allow }) }
    }

    @Test
    fun `the contract follows the name prefix`() {
        assertContains(fileToolsContract("plan_").card(registered("plan_")), "plan_list, plan_read, plan_search: read")
    }
}
