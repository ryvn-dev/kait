@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.files

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
internal class WriteFileInput(
    @Description("The path of the file, such as \"reports/q3.md\". Folders in it that are not there are made.")
    val path: String,
    @Description("The whole text of the file.")
    val content: String,
    @Description("Whether to replace the file when there is one already. Leave it out for false, which is right for a new file.")
    val overwrite: Boolean = false,
)

@Serializable
internal class EditFileInput(
    @Description("The path of the file, such as \"reports/q3.md\".")
    val path: String,
    @Description(
        "The text to replace, exactly as it is in the file, without the line numbers of a read. It must be there once: take in the " +
            "lines around it until it is.",
    )
    val oldText: String,
    @Description("The text to put in its place. Empty takes oldText out.")
    val newText: String,
)

/** What the application's check is shown; refuses arguments that no file could take. */
private fun WriteFileInput.change(most: Long): FileChange = FileChange(
    path = fileNamesIn(path).joinToString("/"),
    kind = if (overwrite) FileChange.Kind.Replace else FileChange.Kind.Create,
    bytes = bytesIn("content", content, most).size,
    oldText = null,
    newText = content,
)

private fun EditFileInput.change(most: Long): FileChange {
    val names = fileNamesIn(path)
    if (oldText.isEmpty()) throw RefusedCall("oldText is empty. Give the text to replace, and put it into newText too when it is to stay.")
    if (oldText == newText) throw RefusedCall("oldText and newText are the same, so there is nothing to change.")
    bytesIn("oldText", oldText, most)
    return FileChange(names.joinToString("/"), FileChange.Kind.Edit, bytesIn("newText", newText, most).size, oldText, newText)
}

private fun bytesIn(name: String, text: String, most: Long): ByteArray = utf8(name, text).also {
    if (it.size > most) throw RefusedCall("$name has ${it.size} bytes, and $most is the most in one call. Change the file in smaller parts.")
}

private const val NOTHING_WRITTEN = "Nothing was written"

/** The `allow` of a write tool: arguments that are refused anyway never reach the application's check. */
private fun <I, C> gate(change: I.() -> FileChange, allowWrite: suspend (FileChange, C) -> ToolDecision): suspend (I, C) -> ToolDecision =
    gate@{ input, context ->
        val asked = try {
            input.change()
        } catch (e: RefusedCall) {
            return@gate ToolDecision.Deny("$NOTHING_WRITTEN: ${e.message}")
        }
        allowWrite(asked, context)
    }

internal fun <C> ToolsBuilder<C>.registerWrites(
    namePrefix: String,
    limits: Limits,
    allowWrite: suspend (FileChange, C) -> ToolDecision,
    root: (C) -> Path,
) {
    val write = "${namePrefix}write"
    val edit = "${namePrefix}edit"
    val read = "${namePrefix}read"
    val most = limits.maxWriteBytes

    writeTool<WriteFileInput>(
        write,
        "Writes the whole text of one file in the folder you work in. A file that is there already is replaced only with overwrite " +
            "= true, and its old text is gone then: to change a part of it use $edit. One call writes at most $most bytes.",
        allow = gate<WriteFileInput, C>({ change(most) }, allowWrite),
        idempotencyKey = { input, context ->
            WriteKey.ofWhole(root(context), input.change(most).path, input.content.toByteArray()).toString()
        },
    ) { input, context, _ ->
        writing(write, root, context, limits, input.path) { name, path ->
            val bytes = bytesIn("content", input.content, most)
            val before = hashAt(path)
            when {
                before == sha256(bytes) -> Plan.Leave("$name has exactly this text already, so nothing was written now.")
                before == null -> Plan.Replace(null, bytes, "Wrote $name, a new file of ${counted(bytes.size, "byte")}.")
                input.overwrite -> Plan.Replace(before, bytes, "Replaced the text of $name, which has ${counted(bytes.size, "byte")} now.")
                else -> throw RefusedCall(
                    "there is a file $name already, with another text. Change a part of it with $edit, or call again with overwrite = true " +
                        "to replace all of it.",
                )
            }
        }
    }

    writeTool<EditFileInput>(
        edit,
        "Replaces oldText by newText in one UTF-8 text file of the folder you work in, and leaves the rest as it is. Read the file " +
            "with $read first. An edit that the file has already is not made again.",
        allow = gate<EditFileInput, C>({ change(most) }, allowWrite),
        idempotencyKey = { input, context ->
            WriteKey.ofEdit(root(context), input.change(most).path, input.oldText.toByteArray(), input.newText.toByteArray()).toString()
        },
    ) { input, context, _ ->
        writing(edit, root, context, limits, input.path) { name, path -> planOf(input, name, path, limits, read) }
    }
}

/** One write, made alone in its file; every refusal, and every failure of the disk before the move, says that nothing was written. */
private suspend fun <C> writing(
    tool: String,
    root: (C) -> Path,
    context: C,
    limits: Limits,
    path: String,
    plan: (name: String, file: Path) -> Plan,
): String = refusing(tool, NOTHING_WRITTEN) {
    val names = fileNamesIn(path)
    val folder = withContext(Dispatchers.IO) { Folder.open(root(context)) }
    WriteTarget(folder, names).write(limits.timeout) { file -> plan(quoted(names), file) }
}

private fun planOf(input: EditFileInput, name: String, path: Path, limits: Limits, read: String): Plan {
    if (attributesOf(path) == null) throw RefusedCall("there is no file $name to edit. List the folder to see what there is.")
    val bytes = bytesOf(path, limits.maxReadBytes)
        ?: throw RefusedCall("$name has more than ${limits.maxReadBytes} bytes, the most that these tools edit.")
    val text = textOf(bytes) ?: throw RefusedCall("$name is not UTF-8 text (${counted(bytes.size, "byte")}). These tools edit text only.")
    val old = input.oldText.toByteArray()
    val new = input.newText.toByteArray()
    val oldPrint = Print.of(old)
    val newPrint = Print.of(new)
    val ends = lineEnds(text)?.takeIf { feedsAlone(input.oldText) }?.let {
        if (feedsAlone(text)) " $it, so write those so in oldText and newText, and the others with \\n." else " $it, so write them so in oldText and newText."
    }.orEmpty()
    return when (val edit = editIn(bytes, oldPrint, newPrint)) {
        is Edit.Done -> {
            val shown = if (new.isEmpty()) "$name does not have oldText" else "$name has newText already and no oldText outside it"
            Plan.Leave(
                "$shown, so nothing was written now. Either the change is there already and nothing is left to do, or oldText is not what " +
                    "the file has at the place you mean: then read the file with $read and copy that place exactly, with some of the lines " +
                    "around it.$ends",
            )
        }
        is Edit.NotThere ->
            throw RefusedCall("oldText is not in $name.$ends Read the file with $read and copy the text exactly, without the line numbers.")
        is Edit.Several -> throw RefusedCall("oldText is in $name at ${edit.places}. Take in more of the lines around the one you mean.")
        is Edit.At -> {
            val after = bytes.copyOfRange(0, edit.start) + new + bytes.copyOfRange(edit.start + old.size, bytes.size)
            if (after.size > limits.maxReadBytes) {
                throw RefusedCall("$name would have ${after.size} bytes then, and ${limits.maxReadBytes} is the most that these tools read.")
            }
            // Else a repeat of this very call would edit the file once more.
            if (editIn(after, oldPrint, newPrint) != Edit.Done) {
                throw RefusedCall("oldText would be in $name again after this edit. Take in more of the lines around it, in oldText and in newText.")
            }
            val line = 1 + (0 until edit.start).count { bytes[it] == '\n'.code.toByte() }
            Plan.Replace(sha256(bytes), after, "Edited $name at line $line.")
        }
    }
}
