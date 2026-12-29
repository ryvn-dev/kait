@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentSpec
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** The limits an agent sets on the files of a run: those sent with its message and those its tools hand over. */
internal class FileLimits(val maxFileBytes: Long, val maxFilesPerRun: Int, val maxFileBytesPerRun: Long, val mediaTypes: Set<String>?) {
    constructor(spec: AgentSpec<*>) : this(spec.maxFileBytes, spec.maxFilesPerRun, spec.maxFileBytesPerRun, spec.fileMediaTypes)
}

/**
 * The files of one run, by id with their bytes: what the run's limits count. They are those sent with its message, those
 * its tools handed over in this process and, for a turn that was resumed, those [stored] finds named in the run's kept
 * state and steps.
 */
internal class RunFiles(private val stored: (suspend () -> List<FileContentPart>)? = null) {
    private val kept = LinkedHashMap<String, Long>()
    private val reading = Mutex()

    @Volatile
    private var read = stored == null

    /** Counts in what the stored run names, once, before the first file of this process is counted. */
    suspend fun startFromStored() {
        if (read) return
        reading.withLock {
            if (read) return
            val named = stored?.invoke().orEmpty()
            synchronized(this) { named.forEach { kept.putIfAbsent(it.id, it.bytes) } }
            read = true
        }
    }

    /** Counts file [id] of [bytes] bytes in; null when it fits or was counted before, else the limit it is over. */
    @Synchronized
    fun admit(id: String, bytes: Long, limits: FileLimits): String? {
        if (id in kept) return null
        if (kept.size >= limits.maxFilesPerRun) {
            return "the run already has ${kept.size} files and maxFilesPerRun is ${limits.maxFilesPerRun}"
        }
        val total = kept.values.sum()
        if (total + bytes > limits.maxFileBytesPerRun) {
            return "it has $bytes bytes, the run's files have $total, and maxFileBytesPerRun is ${limits.maxFileBytesPerRun}"
        }
        kept[id] = bytes
        return null
    }

    /** Takes [id] out again, for a file that was counted in and then not saved. */
    @Synchronized
    fun release(id: String) {
        kept.remove(id)
    }
}

/**
 * What `toolFile` reaches in the handler of tool [toolName] of run [runId]: it counts and hashes what the handler gives,
 * refuses what is over the agent's [limits], and saves the rest in the agent's file store under the run.
 */
internal class ToolFileKeeper(
    private val files: AgentFiles,
    private val limits: FileLimits,
    private val counted: RunFiles,
    private val runId: String,
    private val toolName: String,
) : ToolFiles() {
    override suspend fun keep(bytes: ByteArray, name: String?, mediaType: String?): FileContentPart {
        if (bytes.size > limits.maxFileBytes) throw tooLarge(bytes.size.toLong().toString())
        val copy = bytes.copyOf()
        return save(hex(MessageDigest.getInstance("SHA-256").digest(copy)), copy.size.toLong(), copy, name, mediaType) { ByteArrayInputStream(copy) }
    }

    override suspend fun keep(stream: InputStream, name: String?, mediaType: String?): FileContentPart {
        val copy = withContext(Dispatchers.IO) { Files.createTempFile("kait-file", null) }
        try {
            // The key is the hash, which is known only after the last byte: the stream is copied while it is hashed.
            val read = withContext(Dispatchers.IO) {
                Files.newOutputStream(copy).use { out -> Hashed.of(stream, limits.maxFileBytes) { buffer, count -> out.write(buffer, 0, count) } }
            } ?: throw tooLarge("more than ${limits.maxFileBytes}")
            return save(read.id, read.bytes, read.head, name, mediaType) { Files.newInputStream(copy) }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { Files.deleteIfExists(copy) }
        }
    }

    override suspend fun keep(path: Path, name: String?, mediaType: String?): FileContentPart {
        val read = withContext(Dispatchers.IO) {
            Files.newInputStream(path).use { Hashed.of(it, limits.maxFileBytes) { _, _ -> } }
        } ?: throw tooLarge(withContext(Dispatchers.IO) { runCatching { Files.size(path).toString() }.getOrDefault("more than ${limits.maxFileBytes}") })
        // What the store reads is hashed again: a path can change between the first read and the save.
        val opened = CopyOnWriteArrayList<DigestInputStream>()
        fun changed(): Boolean = opened.any { hex(it.messageDigest.digest()) != read.id }
        val whileSaved = ToolException(
            toolName,
            "The file at '${path.fileName}' changed while it was saved, so it was not kept. Hand over a file that nothing writes to any more, or its bytes.",
        )
        val part = try {
            save(read.id, read.bytes, read.head, name ?: path.fileName?.toString(), mediaType) {
                DigestInputStream(Files.newInputStream(path), MessageDigest.getInstance("SHA-256")).also { opened += it }
            }
        } catch (e: IllegalArgumentException) {
            if (opened.isEmpty()) throw e
            throw whileSaved.apply { addSuppressed(e) }
        }
        if (opened.isNotEmpty() && changed()) {
            // A store that took other bytes than the part names is not believed: its file goes again.
            withContext(NonCancellable) { files.store().delete(runId, setOf(part.id)) }
            counted.release(part.id)
            throw whileSaved
        }
        return part
    }

    /** Checks the limits for the file [id] of [bytes] bytes that starts with [head], and saves what [content] gives. */
    private suspend fun save(id: String, bytes: Long, head: ByteArray, name: String?, mediaType: String?, content: () -> InputStream): FileContentPart {
        val type = mediaType?.takeIf { it.isNotBlank() } ?: sniffed(head)
        if (limits.mediaTypes != null && type !in limits.mediaTypes) {
            throw refused("its media type is $type and fileMediaTypes allows only ${limits.mediaTypes.sorted().joinToString()}", "Hand over a file of an allowed type")
        }
        val part = FileContentPart(id, bytes, type, plainName(name), runId)
        val store = files.store()
        counted.startFromStored()
        counted.admit(id, bytes, limits)?.let { throw refused(it, "Hand over fewer or smaller files") }
        try {
            store.save(runId, part, content)
        } catch (e: Throwable) {
            counted.release(id)
            throw e
        }
        return part
    }

    private fun tooLarge(size: String): ToolException =
        refused("it has $size bytes and maxFileBytes is ${limits.maxFileBytes}", "Hand over a smaller file")

    private fun refused(why: String, instead: String): ToolException = ToolException(
        toolName,
        "The file was not kept: $why. $instead, or raise the limit in the agent's builder.",
    )
}

/** What one read of a file found: its hash as the file's [id], how many [bytes] it has, and its first bytes. */
internal class Hashed(val id: String, val bytes: Long, val head: ByteArray) {
    companion object {
        /** Reads [stream] to its end, giving each buffer to [each]; null once it has more than [most] bytes, and then it reads no further. */
        fun of(stream: InputStream, most: Long, each: (ByteArray, Int) -> Unit): Hashed? {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            var head = ByteArray(0)
            var total = 0L
            while (true) {
                // One byte past the limit is enough to know.
                val wanted = minOf(buffer.size.toLong(), most + 1 - total).toInt()
                val count = stream.read(buffer, 0, wanted)
                if (count < 0) break
                total += count
                if (total > most) return null
                digest.update(buffer, 0, count)
                if (head.size < HEAD_BYTES) head += buffer.copyOf(minOf(count, HEAD_BYTES - head.size))
                each(buffer, count)
            }
            return Hashed(hex(digest.digest()), total, head)
        }
    }
}

private const val HEAD_BYTES = 512

internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** A file name to show: [name] with every character outside `[A-Za-z0-9._-]` replaced and at most 128 long; null for none. */
internal fun plainName(name: String?): String? =
    name?.map { if (it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-") it else '_' }?.joinToString("")?.take(128)?.takeIf { it.isNotEmpty() }

/** The media type the first bytes [head] of a file show, from a short fixed list; `application/octet-stream` for any other. */
internal fun sniffed(head: ByteArray): String {
    fun starts(vararg bytes: Int): Boolean = head.size >= bytes.size && bytes.indices.all { head[it] == bytes[it].toByte() }
    fun at(offset: Int, text: String): Boolean = head.size >= offset + text.length && text.indices.all { head[offset + it] == text[it].code.toByte() }
    return when {
        starts(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "image/png"
        starts(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        at(0, "GIF87a") || at(0, "GIF89a") -> "image/gif"
        at(0, "RIFF") && at(8, "WEBP") -> "image/webp"
        at(0, "RIFF") && at(8, "WAVE") -> "audio/wav"
        at(0, "ID3") || startsMp3Frame(head) -> "audio/mpeg"
        at(0, "%PDF-") -> "application/pdf"
        starts(0x50, 0x4B, 0x03, 0x04) -> "application/zip"
        head.isNotEmpty() && plainText(head) -> "text/plain"
        else -> "application/octet-stream"
    }
}

/** Whether [head] starts with the header of an MPEG audio frame of layer III, which is an MP3 file without a tag. */
private fun startsMp3Frame(head: ByteArray): Boolean = head.size >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE6) == 0xE2

/** Whether [head] is UTF-8 text without control characters other than tab and line ends; a character cut at its end is let pass. */
private fun plainText(head: ByteArray): Boolean {
    val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    val out = java.nio.CharBuffer.allocate(head.size)
    if (decoder.decode(ByteBuffer.wrap(head), out, head.size < HEAD_BYTES).isError) return false
    out.flip()
    return out.none { it < ' ' && it !in "\t\n\r" }
}

/**
 * Runs [block] with [element] in its context, at once and in the caller's job: withContext would drop what [block]
 * returned when a cancellation came meanwhile, and the end of a write is not lost.
 */
internal suspend fun <T> withElement(element: CoroutineContext.Element, block: suspend () -> T): T = suspendCoroutineUninterceptedOrReturn { caller ->
    block.startCoroutineUninterceptedOrReturn(Continuation(caller.context + element, caller::resumeWith))
}
