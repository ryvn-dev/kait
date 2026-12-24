package dev.ryvn.kait.tools.code

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** The most files of one run that are kept. */
internal const val MAX_FILES: Int = 32

/** The most bytes of stdout, and of stderr, that are kept: the first half and the last. */
internal const val MAX_PRINTED_BYTES: Int = 1024 * 1024

/** One file from `/work/out`: [name] is reduced to safe characters, [path] is a name the module made. */
internal class ReturnedFile(val name: String, val path: Path, val size: Long, val sha256: String)

/** What a container sent back. [exitCode] is null when the wrapper never reported one. */
internal class ReturnedOutput(
    val exitCode: Int?,
    val stdout: String,
    val stderr: String,
    val files: List<ReturnedFile>,
    /** Entries that were not kept: over the limits, a link, a device, or a name that is not a plain one in `/work/out`. */
    val leftOut: Int,
    /** False when the stream ended early or was cut at the byte limit. */
    val complete: Boolean,
    /** Whether the wrapper found no space left in the work directory after the program; false when it did not say. */
    val full: Boolean,
    /** The bytes of stdout and stderr together, those that were cut out of the middle included. */
    val printedBytes: Long,
    /** The bytes of the regular files among [leftOut]. */
    val leftOutBytes: Long,
)

/**
 * Reads the tar stream a container sent back: at most [maxBytes] of it, with its files written into the directory [into].
 * The stream is the program's to forge, so no name in it becomes a path and no size in it is believed.
 */
internal fun readOutputTar(
    stream: InputStream,
    into: Path,
    maxBytes: Long,
    maxFiles: Int = MAX_FILES,
): ReturnedOutput = OutputTar(CappedInput(stream, maxBytes), into, maxFiles).read()

private const val BLOCK = 512
private const val MAX_EXTENSION_BYTES = 64 * 1024
private val UNSAFE = Regex("[^A-Za-z0-9._-]")

private class OutputTar(private val input: CappedInput, private val into: Path, private val maxFiles: Int) {
    private val printed = mutableMapOf<String, String>()
    private val files = mutableListOf<ReturnedFile>()
    private var leftOut = 0
    private var printedBytes = 0L
    private var leftOutBytes = 0L

    fun read(): ReturnedOutput {
        val complete = try {
            entries()
            true
        } catch (_: BrokenTar) {
            false
        }
        val exitCode = printed[EXIT]?.trim()?.toIntOrNull()?.takeIf { it in 0..255 }
        return ReturnedOutput(
            exitCode, printed[STDOUT].orEmpty(), printed[STDERR].orEmpty(), files, leftOut, complete,
            full = printed[FULL]?.trim() == "1", printedBytes, leftOutBytes,
        )
    }

    private fun entries() {
        var renamed = false
        while (true) {
            val header = Header(input.exactly(BLOCK))
            if (header.isEnd) return
            when (header.type) {
                'L', 'K' -> renamed = true
                'x' -> renamed = renamed || renames(header.size)
                'g', '5' -> Unit
                else -> {
                    entry(header, renamed)
                    renamed = false
                }
            }
            input.finishEntry(header.size)
        }
    }

    /** Whether an extended header gives the next entry another name or size, which this reader does not follow. */
    private fun renames(size: Long): Boolean {
        if (size > MAX_EXTENSION_BYTES) return true
        val records = input.exactly(size.toInt()).decodeToString()
        return listOf(" path=", " size=", " linkpath=", " GNU.sparse").any { it in records }
    }

    private fun entry(header: Header, renamed: Boolean) {
        val regular = header.type == '0' && !renamed
        if (regular && header.name in setOf(EXIT, FULL, STDOUT, STDERR) && header.name !in printed) {
            printed[header.name] = printed(header.size)
            if (header.name == STDOUT || header.name == STDERR) printedBytes += header.size
            return
        }
        val name = if (regular) plainName(header.name) else null
        if (name == null || files.size >= maxFiles || files.any { it.name == name }) {
            leftOut++
            if (header.type == '0') leftOutBytes += header.size
            return
        }
        val path = into.resolve("file-${files.size}")
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            Files.newOutputStream(path).use { file ->
                input.copy(header.size) { bytes, length ->
                    file.write(bytes, 0, length)
                    digest.update(bytes, 0, length)
                }
            }
        } catch (e: BrokenTar) {
            Files.deleteIfExists(path)
            leftOut++
            throw e
        }
        files += ReturnedFile(name, path, header.size, digest.digest().hex())
    }

    private fun plainName(name: String): String? {
        val file = name.removePrefix("out/")
        if (file == name || file.isEmpty() || '/' in file || file.startsWith(".")) return null
        return file.replace(UNSAFE, "_")
    }

    private fun printed(size: Long): String {
        if (size <= MAX_PRINTED_BYTES) return input.exactly(size.toInt()).decodeToString()
        val half = MAX_PRINTED_BYTES / 2
        val start = input.exactly(half).decodeToString()
        input.copy(size - 2 * half) { _, _ -> }
        return start + Texts.leftOut(size - 2 * half, "bytes") + input.exactly(half).decodeToString()
    }

    private companion object {
        const val EXIT = ".kait/exit"
        const val FULL = ".kait/full"
        const val STDOUT = ".kait/stdout"
        const val STDERR = ".kait/stderr"
    }
}

private class Header(private val block: ByteArray) {
    val isEnd: Boolean = block.all { it == 0.toByte() }
    val type: Char = block[156].toInt().toChar().let { if (it == '\u0000') '0' else it }
    val name: String
    val size: Long

    init {
        if (!isEnd) {
            val sum = block.indices.sumOf { if (it in 148 until 156) ' '.code else block[it].toInt() and 0xFF }
            if (octal(148, 8) != sum.toLong()) throw BrokenTar()
        }
        val prefix = if (text(257, 6) == "ustar") text(345, 155) else ""
        name = if (prefix.isEmpty()) text(0, 100) else "$prefix/${text(0, 100)}"
        size = if (isEnd) 0 else octal(124, 12)
    }

    private fun text(offset: Int, length: Int): String {
        val end = (offset until offset + length).firstOrNull { block[it] == 0.toByte() } ?: (offset + length)
        return block.decodeToString(offset, end)
    }

    private fun octal(offset: Int, length: Int): Long =
        text(offset, length).trim().toLongOrNull(8)?.takeIf { it >= 0 } ?: throw BrokenTar()
}

/** The stream ended early, went over its limit, or is not a tar. */
private class BrokenTar : Exception()

private class CappedInput(private val stream: InputStream, private var left: Long) {
    private val buffer = ByteArray(64 * 1024)
    private var taken = 0L

    fun exactly(length: Int): ByteArray =
        ByteArrayOutputStream(length).also { out -> copy(length.toLong()) { bytes, count -> out.write(bytes, 0, count) } }.toByteArray()

    fun copy(length: Long, sink: (ByteArray, Int) -> Unit) {
        var missing = length
        while (missing > 0) {
            val read = if (left <= 0) -1 else stream.read(buffer, 0, minOf(buffer.size.toLong(), missing, left).toInt())
            if (read < 0) throw BrokenTar()
            missing -= read
            left -= read
            taken += read
            sink(buffer, read)
        }
    }

    /** Skips what was not read of an entry of [size] bytes, whose header was the block before, and its padding. */
    fun finishEntry(size: Long) {
        val end = entryStart + (size + BLOCK - 1) / BLOCK * BLOCK
        copy(end - taken) { _, _ -> }
        entryStart = end + BLOCK
    }

    private var entryStart = BLOCK.toLong()
}
