package dev.ryvn.kait.tools.code

import java.io.ByteArrayOutputStream

/** One entry of a test's tar; [type] is the header's type flag and [claimedSize] the size it states. */
internal class TarEntry(
    val name: String,
    val content: ByteArray = ByteArray(0),
    val type: Char = '0',
    val link: String = "",
    val claimedSize: Long = content.size.toLong(),
) {
    constructor(name: String, content: String) : this(name, content.toByteArray())
}

internal fun tarHeader(entry: TarEntry): ByteArray {
    val header = ByteArray(512)
    fun put(offset: Int, bytes: ByteArray) = bytes.copyInto(header, offset)
    fun octal(offset: Int, digits: Int, value: Long) = put(offset, value.toString(8).padStart(digits, '0').toByteArray())
    put(0, entry.name.toByteArray().also { require(it.size <= 100) })
    octal(100, 7, 420)
    octal(108, 7, 65534)
    octal(116, 7, 65534)
    octal(124, 11, entry.claimedSize)
    octal(136, 11, 0)
    header[156] = entry.type.code.toByte()
    put(157, entry.link.toByteArray())
    put(257, "ustar\u000000".toByteArray())
    header.fill(' '.code.toByte(), 148, 156)
    val sum = header.sumOf { it.toInt() and 0xFF }
    put(148, (sum.toString(8).padStart(6, '0') + "\u0000 ").toByteArray())
    return header
}

internal fun tar(entries: List<TarEntry>, ended: Boolean = true): ByteArray = ByteArrayOutputStream().apply {
    entries.forEach { entry ->
        write(tarHeader(entry))
        write(entry.content)
        write(ByteArray((512 - entry.content.size % 512) % 512))
    }
    if (ended) write(ByteArray(1024))
}.toByteArray()

/** The header name of every entry of a tar, in order, without the entries that only carry a name or attributes for the next one. */
internal fun tarNames(bytes: ByteArray): List<String> {
    val names = mutableListOf<String>()
    var at = 0
    while (at + 512 <= bytes.size && bytes[at] != 0.toByte()) {
        fun text(offset: Int, length: Int) =
            bytes.copyOfRange(at + offset, at + offset + length).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
        if (text(156, 1) !in setOf("x", "g", "L", "K")) names += text(0, 100)
        at += 512 + (text(124, 12).trim().toInt(8) + 511) / 512 * 512
    }
    return names
}

/** The regular files of a tar the module wrote, in order. */
internal fun untar(bytes: ByteArray): List<Pair<String, String>> {
    val files = mutableListOf<Pair<String, String>>()
    var at = 0
    while (at + 512 <= bytes.size && bytes[at] != 0.toByte()) {
        fun text(offset: Int, length: Int) =
            bytes.copyOfRange(at + offset, at + offset + length).takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
        val size = text(124, 12).trim().toInt(8)
        if (text(156, 1).ifEmpty { "0" } == "0") {
            files += text(0, 100) to bytes.copyOfRange(at + 512, at + 512 + size).decodeToString()
        }
        at += 512 + (size + 511) / 512 * 512
    }
    return files
}

/** What the wrapper sends back for a program that ended with [exit] and left its work directory [full] or not. */
internal fun output(
    stdout: String = "",
    stderr: String = "",
    exit: Int = 0,
    files: Map<String, ByteArray> = emptyMap(),
    full: Boolean = false,
): ByteArray =
    tar(
        listOf(
            TarEntry(".kait/exit", exit.toString().padStart(3, '0')),
            TarEntry(".kait/full", if (full) "1" else "0"),
            TarEntry(".kait/stdout", stdout),
            TarEntry(".kait/stderr", stderr),
            TarEntry("out/", type = '5'),
        ) + files.map { (name, content) -> TarEntry("out/$name", content) },
    )
