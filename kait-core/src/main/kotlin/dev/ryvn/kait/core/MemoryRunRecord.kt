package dev.ryvn.kait.core

import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * The record of one run in [InMemoryExecutionStore], kept and dropped with the run; guarded by the store's lock. Each
 * change that starts more work checks [hasRoom] before it changes anything, so a full record refuses it; the end of a
 * started step and the finish are added without asking.
 */
internal class MemoryRunRecord {
    val recordId: String = UUID.randomUUID().toString()
    val events = ArrayList<StoredRunEvent>()

    /** The payload recorded under each event id appendRunEvent was given. */
    private val appended = HashMap<String, JsonObject>()

    /** The alias of each source key, by alias field. */
    private val aliases = HashMap<Pair<String, String>, String>()
    private val counts = HashMap<String, Long>()

    /** The documents of the configurations the run used, by their hashes. */
    val configurations = HashMap<String, JsonObject>()

    fun hasRoom(events: Int = 1): Boolean = this.events.size + events <= MAX_RUN_EVENTS

    /** Records [input] at [atMs], under [eventId] when appendRunEvent gave one, giving each new source key the next alias. */
    fun add(input: RunEventInput, atMs: Long, eventId: String? = null) {
        val mapped = input.refs.mapValues { (field, source) ->
            val space = aliasSpace(field)
            aliases.getOrPut(space to source) { runRecordAlias(space, counts.merge(space, 1L, Long::plus)!!) }
        }
        val payload = storedRunEvent(input, mapped)
        events += StoredRunEvent(events.size.toLong(), recordTime(atMs), payload)
        if (eventId != null) appended[eventId] = payload
        input.document?.let { configurations[configOf(it)] = it }
    }

    /**
     * Null when [eventId] was not appended; true when it was, with the payload [input] maps to; false when it was
     * appended with another one.
     */
    fun repeats(eventId: String, input: RunEventInput): Boolean? {
        val recorded = appended[eventId] ?: return null
        val mapped = input.refs.mapValues { (field, source) -> aliases[aliasSpace(field) to source] ?: return false }
        return storedRunEvent(input, mapped) == recorded
    }
}
