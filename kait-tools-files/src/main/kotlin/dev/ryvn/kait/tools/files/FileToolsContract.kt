package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolContract

/**
 * Experimental: what [fileTools] guarantees and what it does not. Pass the [namePrefix] the kit was registered with, and
 * [writes] true when it got an `allowWrite`.
 */
@ExperimentalKaitApi
public fun fileToolsContract(namePrefix: String = "file_", writes: Boolean = false): ToolContract = ToolContract(
    module = "kait-tools-files",
    reads = listOf("${namePrefix}list", "${namePrefix}read", "${namePrefix}search"),
    writes = if (writes) listOf("${namePrefix}write", "${namePrefix}edit") else emptyList(),
    guarantees = if (writes) OF_EVERY_TOOL + OF_THE_WRITES else OF_EVERY_TOOL,
    notGuaranteed = if (writes) NOT_OF_ANY_TOOL + NOT_OF_THE_WRITES else NOT_OF_ANY_TOOL,
)

private val OF_EVERY_TOOL = listOf(
    "The application picks the folder on every call, from the run's context. The model cannot name one.",
    "A path that is absolute or has .. in it is refused before the application is asked for the folder.",
    "A path that a link leads out of the folder is refused. A list shows each link or says how many its glob left out, a search says " +
        "how many it met, and neither goes through a link that it meets, only through one that the path names and that stays in the folder.",
    "Nothing is left out silently: an answer says when more follows and how to ask for it, when a line is cut and how to see another " +
        "part of it, and how many files and folders it could not read.",
    "A file that is not UTF-8 text is an error of a read, never a text with signs in place of what it could not read.",
    "Once the application gave the folder, a list, a read and a search end within the timeout, also when the disk or a regular expression does not.",
    "No answer and no error the model reads has the path of the folder on the host.",
)

private val OF_THE_WRITES = listOf(
    "No write runs before the application's check allowed that path and that text.",
    "No write goes through a link, also not through one that stays in the folder.",
    "A file that is there is replaced as a whole only when the call says overwrite, and an edit changes the one place that has its old text.",
    "A file has its old text or its new one, wherever the process stops. A file system that cannot replace a file in one step is refused.",
    "A write that the file shows already writes nothing, so an edit asked again is made once, also one that puts in a line and keeps the lines around it.",
    "Two calls of these tools for one file, in one process, do not lose each other's change.",
    "An error that says \"Nothing was written\" is true. A move that fails leaves the outcome unknown (KAIT-E123), and fileWriteLanded says whether the file shows the write.",
)

private val NOT_OF_ANY_TOOL = listOf(
    "Which files a user may see: the model can read every file of the folder it gets.",
    "That a text is safe to follow: a file can hold instructions for the model.",
    "The folder's border against another program that puts a link there while a call runs.",
    "The same lines over several calls when the file changes in between.",
    "That a regular expression uses no processor after its call ended.",
)

private val NOT_OF_THE_WRITES = listOf(
    "The change of another process that writes the same file at the same moment.",
    "That the file is still as the model read it: an edit asks only that its old text is there once.",
    "That an edit asked again is recognised after something else changed the same lines.",
    "That a write ends within the timeout on a disk that does not answer, or is still there after a loss of power.",
    "The owner and the hard links of a file that is replaced.",
)
