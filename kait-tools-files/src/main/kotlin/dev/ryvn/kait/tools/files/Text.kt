package dev.ryvn.kait.tools.files

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction.REPORT
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption.READ

internal const val CHUNK = 65_536

/** The bytes of the file at [path], or null when there are more than [limit]; [step] is called at each piece. */
internal fun bytesOf(path: Path, limit: Long, step: () -> Unit = {}): ByteArray? {
    opened(path, READ).use { channel ->
        val bytes = ByteArrayOutputStream()
        val piece = ByteBuffer.allocate(CHUNK)
        while (channel.read(piece.clear()) >= 0) {
            step()
            bytes.write(piece.array(), 0, piece.position())
            if (bytes.size() > limit) return null
        }
        return bytes.toByteArray()
    }
}

/** Opens the file at [path], and not what a link of that name leads to. */
internal fun opened(path: Path, vararg options: OpenOption): SeekableByteChannel = try {
    Files.newByteChannel(path, setOf(*options, NOFOLLOW_LINKS))
} catch (_: IllegalArgumentException) {
    // A file system without links, such as that of a ZIP file, does not know the option.
    Files.newByteChannel(path, setOf(*options))
}

/** The text in [bytes], or null when they are not UTF-8 or hold a NUL, which no text has. */
internal fun textOf(bytes: ByteArray): String? = try {
    Charsets.UTF_8.newDecoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT).decode(ByteBuffer.wrap(bytes))
        .toString().takeUnless { '\u0000' in it }
} catch (_: CharacterCodingException) {
    null
}

/** The UTF-8 bytes of [text], the model's [name] argument; refuses what [textOf] would not read back. */
internal fun utf8(name: String, text: String): ByteArray {
    if ('\u0000' in text) throw RefusedCall("$name has a NUL character, which no text file has. Leave it out.")
    return whole(name, text)
}

/** The UTF-8 bytes of [text], the model's [name] argument, when each of its characters is whole. */
internal fun whole(name: String, text: String): ByteArray {
    val bytes = try {
        Charsets.UTF_8.newEncoder().onMalformedInput(REPORT).onUnmappableCharacter(REPORT).encode(CharBuffer.wrap(text))
    } catch (_: CharacterCodingException) {
        throw RefusedCall("$name has half a character: a surrogate without its other half. Send the whole character, or leave it out.")
    }
    return ByteArray(bytes.remaining()).also(bytes::get)
}

/** Says that lines of [text] end in a carriage return too, which no read shows; null when none does. */
internal fun lineEnds(text: String): String? {
    val returned = text.indices.count { it > 0 && text[it] == '\n' && text[it - 1] == '\r' }
    return when (returned) {
        0 -> null
        text.count { it == '\n' } -> "Its lines end in \\r\\n"
        else -> "Some of its lines end in \\r\\n"
    }
}

/** Whether a line of [text] ends in a line feed without a carriage return before it. */
internal fun feedsAlone(text: String): Boolean = text.indices.any { text[it] == '\n' && (it == 0 || text[it - 1] != '\r') }

/** The lines of [text], without what ends them; a line end at the very end begins no further line. */
internal fun linesOf(text: String): Sequence<String> = if (text.isEmpty()) emptySequence() else sequence {
    var at = 0
    while (at < text.length) {
        val end = text.indexOf('\n', at).let { if (it < 0) text.length else it }
        yield(text.substring(at, if (end > at && end < text.length && text[end - 1] == '\r') end - 1 else end))
        at = end + 1
    }
}
