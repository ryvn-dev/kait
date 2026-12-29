package dev.ryvn.kait.tools.files

import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Path

/**
 * Experimental: whether the file has what the write that declared [key] was to put there. Use it to settle a write whose
 * outcome is unknown (KAIT-E123), once the process that made it has ended:
 *
 * ```
 * for (write in store.openWrites()) {
 *     if (fileWriteLanded(folder, write.unknown.key)) store.reconcileCompleted(write.runId, write.step, "The file has the change.")
 *     else store.reconcileFailed(write.runId, write.step, "The file does not have the change.")
 * }
 * ```
 *
 * [root] is the folder that the `root` function of [fileTools] returned for the run. False says that the file does not
 * show the write: it never landed, or something changed the file since. Throws IOException when the file cannot be read,
 * and IllegalArgumentException when [key] is not of a write tool of [fileTools] in [root].
 */
@ExperimentalKaitApi
public suspend fun fileWriteLanded(root: Path, key: String): Boolean {
    val write = requireNotNull(WriteKey.from(key)) {
        "fileWriteLanded got a key that no write tool of fileTools declared. Pass the key of the open write, and only for calls of those tools."
    }
    require(write.folder == printOf(root)) {
        "fileWriteLanded got the key of a write in another folder. Pass the folder that root of fileTools returned for that run."
    }
    return withContext(Dispatchers.IO) {
        try {
            val path = Folder.open(root).forWriting(namesIn(write.path))
            attributesOf(path) != null && write.shownBy(path)
        } catch (e: RefusedCall) {
            throw IOException("The file of the write cannot be looked at: ${e.message}", e)
        }
    }
}

/** The idempotency key of a write, which says what the file has once it landed; it holds no path of the host and no text. */
internal class WriteKey private constructor(private val what: String, val folder: String, val path: String) {
    fun shownBy(file: Path): Boolean {
        val parts = what.split('|')
        if (parts.size == 2) return hashAt(file) == parts[1]
        val bytes = bytesOf(file, MAX_BYTES) ?: throw IOException("The file of the write has more than $MAX_BYTES bytes.")
        return editIn(bytes, checkNotNull(Print.from(parts[1])), checkNotNull(Print.from(parts[2]))) == Edit.Done
    }

    override fun toString(): String = "$what|$folder|$path"

    companion object {
        fun ofWhole(root: Path, path: String, text: ByteArray): WriteKey = WriteKey("write|${sha256(text)}", printOf(root), path)

        fun ofEdit(root: Path, path: String, old: ByteArray, new: ByteArray): WriteKey =
            WriteKey("edit|${Print.of(old)}|${Print.of(new)}", printOf(root), path)

        fun from(key: String): WriteKey? {
            val (what, folder, path) = PATTERN.matchEntire(key)?.destructured ?: return null
            return WriteKey(what, folder, path)
        }

        private const val PRINT = "[0-9]{1,9}-[0-9a-f]{1,16}-[0-9a-f]{64}"
        private val PATTERN = Regex("(write\\|[0-9a-f]{64}|edit\\|$PRINT\\|$PRINT)\\|([0-9a-f]{16})\\|(.+)", RegexOption.DOT_MATCHES_ALL)
    }
}

/** Tells one folder from another without its path; two run contexts with folders of their own never share a key. */
private fun printOf(root: Path): String {
    val absolute = root.toAbsolutePath()
    val name = if (root.fileSystem == FileSystems.getDefault()) absolute.toString() else absolute.toUri().toString()
    return sha256(name.toByteArray()).take(16)
}
