@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StopRequest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Whether the run still has to come to this request: until then no step starts, and one that finishes the run is never over. */
internal val StopRequest.open: Boolean get() = !resumable || !seen

/** The request's ending as the state of a run, the run record and the store's column name it. */
internal val StopRequest.ending: String get() = if (resumable) "resumable" else "finish"

/** Whether a new request, [resumable] or not, takes the place of this one; otherwise this one stays. */
internal fun StopRequest.givesWayTo(resumable: Boolean): Boolean = this.resumable && (seen || !resumable)

/** Whether a save of the run as [status] with [state] comes to this request: the state names it, or the run is at rest. */
internal fun StopRequest.seenBy(status: RunStatus, state: JsonElement): Boolean =
    (resumable && status == RunStatus.Waiting) || stopIdIn(state) == id

/** The id of the request that a run's [state] says it saw; null when it names none. */
internal fun stopIdIn(state: JsonElement): String? =
    (((state as? JsonObject)?.get("stop") as? JsonObject)?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The event a store records for this request, which names its ending and neither who asked nor why. */
internal fun StopRequest.fact(): RunEventInput = storeFact("run.stopRequested", "ending" to ending)

/** Checks the [note] of a decision. */
internal fun requireNote(note: String) {
    require(note.isNotBlank() && note.length <= ApprovalRecord.MAX_NOTE_LENGTH && note.none { it.isISOControl() }) {
        "note must be text of 1 to ${ApprovalRecord.MAX_NOTE_LENGTH} characters on one line, with no control characters; got " +
            "${note.length} characters. Leave it out, or shorten it and keep the rest in your own records."
    }
}
