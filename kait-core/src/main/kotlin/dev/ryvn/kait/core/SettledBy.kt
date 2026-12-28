@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

/** Experimental: who settled a step whose outcome was unknown, as `reconcileCompleted` or `reconcileFailed` was told. */
@ExperimentalKaitApi
public class SettledBy internal constructor(
    /** Who settled it, as given; null when only a [note] was. */
    public val by: String?,
    /** What was looked at or why, as given; null when only [by] was. */
    public val note: String?,
    /** When it was settled, on the store's time. */
    public val at: Instant,
) {
    override fun equals(other: Any?): Boolean = other is SettledBy && by == other.by && note == other.note && at == other.at

    override fun hashCode(): Int = listOf(by, note, at).hashCode()

    override fun toString(): String = "SettledBy(by=$by, note=$note, at=$at)"
}

/**
 * Experimental: who settled this step and why, or null: the step has no end, the call that ran it recorded the end, or
 * whoever settled it gave neither `by` nor `note`.
 */
@ExperimentalKaitApi
public val StepRecord.settledBy: SettledBy?
    get() {
        val payload = (end as? JsonObject)?.takeIf { it.numberField("v") == 1 }
        val fields = payload?.get("settled") as? JsonObject ?: return null
        val at = fields.textField("at")?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return null
        return SettledBy(fields.textField("by"), fields.textField("note"), at)
    }

/** This end of a step, with who settled it and why, at the time [now] gives; unchanged when nobody said. */
internal inline fun JsonObject.settled(by: String?, note: String?, now: () -> Instant): JsonObject {
    if (by == null && note == null) return this
    val settled = buildJsonObject {
        by?.let { put("by", it) }
        note?.let { put("note", it) }
        put("at", now().toString())
    }
    return JsonObject(this + ("settled" to settled))
}
