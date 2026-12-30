package dev.ryvn.kait.tools.files

import java.security.MessageDigest

/** What is kept of a text so that it can be found in a file without having it: its [length] in bytes and two hashes of it. */
internal class Print private constructor(val length: Int, private val rolling: Long, private val sha: String) {
    /** Where the text begins in [bytes], from the front. */
    fun placesIn(bytes: ByteArray): Places {
        if (length == 0 || length > bytes.size) return Places(emptyList(), more = false)
        var leaving = 1L
        repeat(length - 1) { leaving *= BASE }
        val starts = mutableListOf<Int>()
        var hash = rollingOf(bytes, length)
        for (start in 0..bytes.size - length) {
            if (start > 0) hash = (hash - bytes[start - 1] * leaving) * BASE + bytes[start + length - 1]
            if (hash != rolling || sha256(bytes, start, length) != sha) continue
            if (starts.size == MOST_PLACES) return Places(starts, more = true)
            starts += start
        }
        return Places(starts, more = false)
    }

    override fun toString(): String = "$length-${rolling.toULong().toString(16)}-$sha"

    companion object {
        fun of(text: ByteArray): Print = Print(text.size, rollingOf(text, text.size), sha256(text))

        /** The print that [toString] wrote; null when [written] is none. */
        fun from(written: String): Print? {
            val parts = written.split('-')
            if (parts.size != 3 || !SHA_256.matches(parts[2])) return null
            val length = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return Print(length, parts[1].toULongOrNull(16)?.toLong() ?: return null, parts[2])
        }

        private fun rollingOf(bytes: ByteArray, length: Int): Long {
            var hash = 0L
            for (index in 0 until length) hash = hash * BASE + bytes[index]
            return hash
        }

        private const val BASE = 1_099_511_628_211L
    }
}

/** Beyond so many places an edit is refused anyway; it bounds the work on a file made of one repeated text. */
private const val MOST_PLACES = 1_000

internal val SHA_256 = Regex("[0-9a-f]{64}")

internal fun sha256(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): String =
    hex(MessageDigest.getInstance("SHA-256").apply { update(bytes, offset, length) }.digest())

internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

/** Where a text is; [more] when it is at further places too. */
internal class Places(val starts: List<Int>, val more: Boolean)

/** What an edit is to do in a file as it is. */
internal sealed interface Edit {
    /** The old text is there once, at [start]. */
    class At(val start: Int) : Edit

    /** The file is as the edit leaves it: the new text is there, and the old text only as a part of it. */
    data object Done : Edit

    data object NotThere : Edit

    class Several(val places: String) : Edit
}

/**
 * What replacing the text of [old] by that of [new] is to do in a file of [bytes]. A place of the old text that lies in
 * the new one does not count: so a line put in after an anchor, which stays in the file, is not put in again.
 */
internal fun editIn(bytes: ByteArray, old: Print, new: Print): Edit {
    val olds = old.placesIn(bytes)
    if (olds.more) return Edit.Several("more than $MOST_PLACES places")
    val news = new.placesIn(bytes)
    // Were the old text a part of the new one, it would be there at least as often: so when there are more new ones, it is not.
    fun inNew(start: Int) = !news.more && news.starts.any { it <= start && start + old.length <= it + new.length }
    val own = olds.starts.filterNot(::inNew)
    return when {
        own.isEmpty() -> if (news.starts.isNotEmpty() || new.length == 0) Edit.Done else Edit.NotThere
        olds.starts.size == 1 -> Edit.At(own.single())
        else -> Edit.Several("${olds.starts.size} places")
    }
}
