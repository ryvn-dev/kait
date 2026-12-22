package dev.ryvn.kait.core

import dev.ryvn.kait.Message
import java.util.IdentityHashMap

/**
 * The messages of a run, each under an id it keeps while hooks drop, add or move messages around it. The discarded ones
 * are a rejected answer and its feedback: the model still reads them, and an accepted answer replaces them.
 */
internal class RunMessages : AbstractList<Message>() {
    private class Entry(val id: Int, val message: Message, var discarded: Boolean = false)

    private val entries = ArrayList<Entry>()
    private var nextId = 0

    override val size: Int get() = entries.size

    override fun get(index: Int): Message = entries[index].message

    val ids: List<Int> get() = entries.map { it.id }

    val discardedIds: List<Int> get() = entries.filter { it.discarded }.map { it.id }

    /** The messages that are not discarded. */
    val visible: List<Message> get() = entries.filterNot { it.discarded }.map { it.message }

    fun append(message: Message) {
        entries += entry(message)
    }

    /** Takes over the [messages] of a stored turn under their [ids], those of [discarded] discarded. */
    fun restore(messages: List<Message>, ids: List<Int>, discarded: List<Int>) {
        messages.zip(ids) { message, id -> entries += Entry(id, message, id in discarded) }
        nextId = (ids.maxOrNull() ?: -1) + 1
    }

    /** Discards [message], unless a hook already dropped it. */
    fun discard(message: Message) {
        entries.lastOrNull { it.message === message }?.discarded = true
    }

    /** Removes the discarded messages, but never [answer]. */
    fun removeDiscarded(answer: Message) {
        entries.removeAll { it.discarded && it.message !== answer }
    }

    /** Replaces the messages with [next], as a hook that was shown all of them returned it. */
    fun replace(next: List<Message>) {
        val followed = follow(entries, next)
        entries.clear()
        entries += followed
    }

    /** Replaces the [visible] messages with [next]; the discarded ones stay, before the messages that came after them. */
    fun replaceVisible(next: List<Message>) {
        val (hidden, shown) = entries.partition { it.discarded }
        val discarded = hidden.map { it.message }
        val newer = discarded.map { visibleAfter(this, discarded, it) }
        val followed = follow(shown, next)
        entries.clear()
        entries += followed
        hidden.zip(newer) { entry, after -> entries.add(positionBefore(this, discarded, after), entry) }
    }

    private fun entry(message: Message): Entry = Entry(nextId++, message)

    /** [next] as entries: one of the messages [was] held keeps its id, a copy of a discarded one too; any other is new. */
    private fun follow(was: List<Entry>, next: List<Message>): List<Entry> {
        val left = was.associateByTo(IdentityHashMap()) { it.message }
        val same = next.map { left.remove(it) }
        val copied = if (left.values.any { it.discarded }) copies(was, next, same) else same
        return next.mapIndexed { index, message ->
            same[index] ?: copied[index]?.takeIf { it.discarded }?.let { Entry(it.id, message, discarded = true) } ?: entry(message)
        }
    }

    /**
     * For each of [next], the entry of [was] it equals in a longest common subsequence of both, the latest one, so equal
     * words said twice are told apart by what stands around them. [same] holds the entries whose very message is in [next].
     */
    private fun copies(was: List<Entry>, next: List<Message>, same: List<Entry?>): List<Entry?> {
        val kept = same.filterNotNull().toSet()
        fun matches(i: Int, j: Int): Boolean =
            if (same[j] != null || was[i] in kept) same[j] === was[i] else was[i].message == next[j]

        val length = Array(was.size + 1) { IntArray(next.size + 1) }
        for (i in was.indices) for (j in next.indices) {
            length[i + 1][j + 1] = if (matches(i, j)) length[i][j] + 1 else maxOf(length[i][j + 1], length[i + 1][j])
        }
        val copied = arrayOfNulls<Entry>(next.size)
        var i = was.size
        var j = next.size
        while (i > 0 && j > 0) {
            when {
                matches(i - 1, j - 1) -> copied[--j] = was[--i]
                length[i - 1][j] >= length[i][j - 1] -> i--
                else -> j--
            }
        }
        return copied.asList()
    }
}
