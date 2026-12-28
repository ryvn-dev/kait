@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.canonicalArgumentsHash
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The request header a client repeats to get the first answer again. */
internal const val IDEMPOTENCY_KEY: String = "Idempotency-Key"

/** The response header of an answer that was kept for a key, not made for this request. */
internal const val IDEMPOTENT_REPLAYED: String = "Idempotent-Replayed"

/** The most characters a key may have. */
internal const val MAX_IDEMPOTENCY_KEY_LENGTH: Int = 255

/** The answer a turn ended with, as the route that ran it sent it. */
internal class KeptAnswer(val status: HttpStatusCode, val body: String)

/** What a key was first sent for: the turn, by the store's [runId], and a hash of its message and conversation. */
internal data class KeyedRequest(val runId: String, val request: String) {
    constructor(runId: String, message: String, conversationId: String?) : this(
        runId,
        canonicalArgumentsHash(
            buildJsonObject {
                put("message", message)
                put("conversationId", conversationId)
            },
        ),
    )
}

/**
 * The keys of start requests and the answers kept for them, in [store]. Each record is a run of its own that is created
 * finished: it never changes, no job finds it to resume, and it goes when finished runs are deleted. Keys are given to it
 * scoped under their caller.
 */
internal class IdempotencyKeys(private val store: RunLeases) {
    /** What [key] was first sent for; null for a new one. */
    suspend fun requestOf(key: String): KeyedRequest? = read(keyRecord(key))?.let(::requestIn)

    /** Records that [key] is for [request], and returns what it is for: another request may have been first. */
    suspend fun claim(key: String, request: KeyedRequest): KeyedRequest = requestIn(
        record(keyRecord(key)) {
            put("runId", request.runId)
            put("request", request.request)
        },
    )

    /** The id of the answer to [request], sent with [key]. */
    fun answerId(key: String, request: KeyedRequest): String =
        recordId("answer", keyRecord(key), request.runId, request.request)

    /** Links turn [runId] to [answerId], for [answerIdOf]; false when another key's request has the turn. */
    suspend fun link(runId: String, answerId: String): Boolean =
        record(recordId("turn", runId)) {
            put("runId", runId)
            put("answer", answerId)
        }.text("answer") == answerId

    /** The id of the answer that turn [runId] still owes a key; null for a turn that was started without one. */
    suspend fun answerIdOf(runId: String): String? = read(recordId("turn", runId))?.text("answer")

    suspend fun answer(answerId: String): KeptAnswer? =
        read(answerId)?.let { KeptAnswer(HttpStatusCode.fromValue(it.getValue("status").jsonPrimitive.int), it.text("body")) }

    /**
     * Runs [block], which runs turn [runId] and keeps what it ends with as [answerId], as the only request that does: the
     * turn is finished before its answer is kept, and until then another request is refused as `StepRunning`, not told that
     * the turn is over. `RunFinished` for [runId] says that the answer was kept, or was and is deleted.
     */
    suspend fun <T> holding(answerId: String, runId: String, block: suspend () -> T): T {
        var held = false
        return try {
            store.withRunLease(answerId) {
                held = true
                block()
            }
        } catch (e: ExecutionConflictException) {
            if (held || e.reason != ExecutionConflictReason.RunFinished && e.reason != ExecutionConflictReason.RunNotFound) throw e
            throw ExecutionConflictException(runId, ExecutionConflictReason.RunFinished).also { it.addSuppressed(e) }
        }
    }

    /** Keeps what turn [runId] ended with, inside [holding]. */
    suspend fun keep(answerId: String, runId: String, answer: KeptAnswer) {
        record(answerId) {
            put("runId", runId)
            put("status", answer.status.value)
            put("body", answer.body)
        }
    }

    /** The stop that brought turn [runId] to rest or, when it is [finished], ended it; null when none did. */
    suspend fun stopOf(runId: String, finished: Boolean): StopRequest? {
        val stop = (store as? RunStops)?.stopRequest(runId)?.takeIf { it.seen && it.resumable != finished } ?: return null
        return stop.takeIf { finished || store.loadRun(runId)?.run?.status == RunStatus.Waiting }
    }

    private fun keyRecord(key: String): String = recordId("key", key)

    private fun recordId(kind: String, vararg of: String): String =
        "kait-idempotency-$kind:" + canonicalArgumentsHash(
            buildJsonObject { of.forEachIndexed { index, part -> put(index.toString(), part) } },
        )

    private suspend fun record(id: String, fields: JsonObjectBuilder.() -> Unit): JsonObject {
        val state = buildJsonObject {
            put("kaitIdempotency", 1)
            fields()
        }
        return try {
            store.saveRun(id, RunStatus.Finished, state, RunSnapshot.NO_VERSION)
            state
        } catch (e: ExecutionConflictException) {
            // With no record there, other changes kept the database from taking this one: nothing ran, so asking again is safe.
            read(id) ?: throw ExecutionConflictException(id, ExecutionConflictReason.StepRunning).also { it.addSuppressed(e) }
        }
    }

    private suspend fun read(id: String): JsonObject? = store.loadRun(id)?.run?.state as? JsonObject

    private fun requestIn(state: JsonObject) = KeyedRequest(state.text("runId"), state.text("request"))

    private fun JsonObject.text(field: String): String = getValue(field).jsonPrimitive.content
}

/** The [key] of an `Idempotency-Key` header, or the [problem] with it. */
internal class KeyHeader(val key: String?, val problem: String?)

/**
 * The key in [values], the `Idempotency-Key` headers of a request; null without one. A key is text in double quotes, as the
 * IETF draft writes it (a String of RFC 9651), or the same characters without them, as many clients send it.
 */
internal fun idempotencyKeyIn(values: List<String>): KeyHeader? {
    if (values.isEmpty()) return null
    fun bad(problem: String) = KeyHeader(
        null,
        "Header $IDEMPOTENCY_KEY $problem, and nothing was run. Send one new random value, such as a UUID, for each new " +
            "request, and the same value when you send that request again.",
    )
    val value = values.singleOrNull()?.trim() ?: return bad("was sent ${values.size} times")
    val quoted = value.startsWith('"')
    val key = if (quoted) unquoted(value) ?: return bad("starts with a double quote and is not one text in double quotes") else value
    return when {
        key.isBlank() -> bad("is empty")
        key.length > MAX_IDEMPOTENCY_KEY_LENGTH -> bad("has ${key.length} characters, and at most $MAX_IDEMPOTENCY_KEY_LENGTH are taken")
        key.any { it !in ' '..'~' } -> bad("has a character that is not printable ASCII")
        !quoted && key.any { it == ' ' || it == ',' || it == '"' } ->
            bad("has a space, a comma or a double quote, which it may have only as text in double quotes")
        else -> KeyHeader(key, null)
    }
}

/** The text of the RFC 9651 String [value], which starts with a double quote; null when it is not exactly one. */
private fun unquoted(value: String): String? {
    val text = StringBuilder()
    var at = 1
    while (at < value.length) {
        when (val char = value[at]) {
            '"' -> return text.toString().takeIf { at == value.lastIndex }
            '\\' -> text.append(value.getOrNull(++at)?.takeIf { it == '"' || it == '\\' } ?: return null)
            else -> text.append(char)
        }
        at++
    }
    return null
}

internal fun idempotencyKeyReused(): KaitErrorResponse = errorResponse(
    "idempotency_key_reused",
    "This $IDEMPOTENCY_KEY was already sent with another request: another message, conversationId or run id. Nothing was " +
        "run. Send the first request again as it was to get its answer, or use a new key for a new request.",
    retryable = false,
    code = "KAIT-E290",
)
