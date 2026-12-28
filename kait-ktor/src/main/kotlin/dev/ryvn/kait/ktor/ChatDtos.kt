@file:OptIn(ExperimentalSerializationApi::class, ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Usage
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Request body for the chat routes; [conversationId] is namespaced under the authenticated principal. Unlike the
 * response bodies, which the routes build and clients only decode, it has a public constructor because clients build
 * it; its fields are the JSON request schema, and a field added later will be optional, set with a `with` function.
 */
@Serializable
public class ChatRequest(
    /** User message for this turn; must not be blank. */
    public val message: String,
    /** Client conversation id, namespaced under the principal; null or blank runs stateless with no history. */
    public val conversationId: String? = null,
) {
    /** Returns a copy with [message] replaced. */
    public fun withMessage(message: String): ChatRequest = ChatRequest(message, conversationId)

    /** Returns a copy with [conversationId] replaced. */
    public fun withConversationId(conversationId: String?): ChatRequest = ChatRequest(message, conversationId)

    override fun equals(other: Any?): Boolean =
        other is ChatRequest && message == other.message && conversationId == other.conversationId

    override fun hashCode(): Int = listOf(message, conversationId).hashCode()

    override fun toString(): String = "ChatRequest(message=$message, conversationId=$conversationId)"
}

/** Response body for `POST` chat and the SSE `completed` event. */
@Serializable
public class ChatResponse internal constructor(
    /** Final answer text. */
    public val text: String,
    /** Wire finish reason, one of `STOP`, `TOOL_CALLS`, `LENGTH` (a truncated answer), `CONTENT_FILTER` or `UNKNOWN`. */
    public val finishReason: String,
    /** Token usage for the run; `null` in the JSON when the run recorded no tokens, and null when the field is absent. */
    public val usage: Usage? = null,
    /** Id of the run that answered, on a `POST` response and on streamed events; empty when the run had none. */
    public val runId: String = "",
    /** `runId:sequence` on a streamed event; empty in a `POST` response, which is not an event. */
    public val eventId: String = "",
    /** Position of a streamed event in its run, starting at 0; 0 in a `POST` response. */
    public val sequence: Long = 0,
    /** Body schema version; currently 2. */
    public val schemaVersion: Int = 2,
) {
    override fun equals(other: Any?): Boolean =
        other is ChatResponse &&
            text == other.text &&
            finishReason == other.finishReason &&
            usage == other.usage &&
            runId == other.runId &&
            eventId == other.eventId &&
            sequence == other.sequence &&
            schemaVersion == other.schemaVersion

    override fun hashCode(): Int =
        listOf(text, finishReason, usage, runId, eventId, sequence, schemaVersion).hashCode()

    override fun toString(): String =
        "ChatResponse(text=$text, finishReason=$finishReason, usage=$usage, runId=$runId, " +
            "eventId=$eventId, sequence=$sequence, schemaVersion=$schemaVersion)"
}

/** Structured error detail inside [KaitErrorResponse]. */
@Serializable
public class KaitError internal constructor(
    /** Machine-readable error category, e.g. `rate_limited` or `unauthorized`. */
    public val type: String,
    /** Human-readable error summary, safe to show to clients. */
    public val message: String,
    /** Whether retrying the same request may succeed. */
    public val retryable: Boolean,
    /** Stable KAIT error code when the failure has one, else null. */
    public val code: String? = null,
    /**
     * Experimental: the run the failure happened in, named as the route's other answers name it, so a client can match
     * the failure with that run's events and the server's logs; absent from the JSON when null: a failure before any
     * run exists, a 404, a start refused at capacity, and a chat `POST`, which learns its run's id only from an answer.
     */
    @ExperimentalKaitApi
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val runId: String? = null,
    /**
     * Experimental: why it is not known whether a write took effect, for the types `unknown_outcome` and `step_running`:
     * `no_check`, `nothing_found`, `check_failed` or `still_running`. Absent from the JSON when null. The write's idempotency
     * key is never in an answer: the server has it.
     */
    @ExperimentalKaitApi
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val why: String? = null,
    /** Experimental: when that write began, on the store's time, as an ISO 8601 instant; absent from the JSON when null. */
    @ExperimentalKaitApi
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val since: String? = null,
) {
    internal fun with(
        message: String = this.message,
        retryable: Boolean = this.retryable,
        runId: String? = this.runId,
        why: String? = this.why,
        since: String? = this.since,
    ): KaitError = KaitError(type, message, retryable, code, runId, why, since)

    override fun equals(other: Any?): Boolean =
        other is KaitError &&
            type == other.type &&
            message == other.message &&
            retryable == other.retryable &&
            code == other.code &&
            runId == other.runId &&
            why == other.why &&
            since == other.since

    override fun hashCode(): Int = listOf(type, message, retryable, code, runId, why, since).hashCode()

    override fun toString(): String =
        "KaitError(type=$type, message=$message, retryable=$retryable, code=$code, runId=$runId, why=$why, since=$since)"
}

/** Structured error body: `{"error":{"type":...,"message":...,"retryable":...}}`. */
@Serializable
public class KaitErrorResponse internal constructor(
    /** The structured error detail. */
    public val error: KaitError,
) {
    override fun equals(other: Any?): Boolean =
        other is KaitErrorResponse &&
            error == other.error

    override fun hashCode(): Int = listOf(error).hashCode()

    override fun toString(): String = "KaitErrorResponse(error=$error)"
}

/** Payload of the SSE `token` event: one streamed text chunk. */
@Serializable
public class ChatTokenEvent internal constructor(
    /** Streamed text chunk to append to the answer so far. */
    public val text: String,
    /** Id of the run that emitted the event; empty when the run had none. */
    public val runId: String = "",
    /** `runId:sequence`; empty when the run had none. */
    public val eventId: String = "",
    /** Position of the event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Body schema version; currently 2. */
    public val schemaVersion: Int = 2,
) {
    override fun equals(other: Any?): Boolean =
        other is ChatTokenEvent &&
            text == other.text &&
            runId == other.runId &&
            eventId == other.eventId &&
            sequence == other.sequence &&
            schemaVersion == other.schemaVersion

    override fun hashCode(): Int = listOf(text, runId, eventId, sequence, schemaVersion).hashCode()

    override fun toString(): String =
        "ChatTokenEvent(text=$text, runId=$runId, eventId=$eventId, " +
            "sequence=$sequence, schemaVersion=$schemaVersion)"
}

/** Payload of the SSE `tool_started` event. */
@Serializable
public class ChatToolStartedEvent internal constructor(
    /** Provider-assigned id of the tool call. */
    public val id: String,
    /** Registered tool name. */
    public val name: String,
    /** Tool arguments; null unless `exposeToolPayloads` is enabled. */
    public val arguments: JsonObject? = null,
    /** Id of the run that emitted the event; empty when the run had none. */
    public val runId: String = "",
    /** `runId:sequence`; empty when the run had none. */
    public val eventId: String = "",
    /** Position of the event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Body schema version; currently 2. */
    public val schemaVersion: Int = 2,
) {
    override fun equals(other: Any?): Boolean =
        other is ChatToolStartedEvent &&
            id == other.id &&
            name == other.name &&
            arguments == other.arguments &&
            runId == other.runId &&
            eventId == other.eventId &&
            sequence == other.sequence &&
            schemaVersion == other.schemaVersion

    override fun hashCode(): Int = listOf(id, name, arguments, runId, eventId, sequence, schemaVersion).hashCode()

    override fun toString(): String =
        "ChatToolStartedEvent(id=$id, name=$name, arguments=$arguments, runId=$runId, " +
            "eventId=$eventId, sequence=$sequence, schemaVersion=$schemaVersion)"
}

/** Payload of the SSE `tool_finished` event. */
@Serializable
public class ChatToolFinishedEvent internal constructor(
    /** Provider-assigned id of the tool call. */
    public val id: String,
    /** Registered tool name. */
    public val name: String,
    /** Raw tool result text; null unless `exposeToolPayloads` is enabled. */
    public val result: String? = null,
    /** True when the tool returned an error result or failed. */
    public val isError: Boolean,
    /** Tool-call outcome, one of `Completed`, `Failed`, `Rejected`, `Cancelled` or `Unknown`; `Failed` or `Completed` (by [isError]) when absent. */
    public val outcome: String = if (isError) "Failed" else "Completed",
    /** Id of the run that emitted the event; empty when the run had none. */
    public val runId: String = "",
    /** `runId:sequence`; empty when the run had none. */
    public val eventId: String = "",
    /** Position of the event in its run, starting at 0. */
    public val sequence: Long = 0,
    /** Body schema version; currently 2. */
    public val schemaVersion: Int = 2,
) {
    override fun equals(other: Any?): Boolean =
        other is ChatToolFinishedEvent &&
            id == other.id &&
            name == other.name &&
            result == other.result &&
            isError == other.isError &&
            outcome == other.outcome &&
            runId == other.runId &&
            eventId == other.eventId &&
            sequence == other.sequence &&
            schemaVersion == other.schemaVersion

    override fun hashCode(): Int =
        listOf(id, name, result, isError, outcome, runId, eventId, sequence, schemaVersion).hashCode()

    override fun toString(): String =
        "ChatToolFinishedEvent(id=$id, name=$name, result=$result, isError=$isError, outcome=$outcome, " +
            "runId=$runId, eventId=$eventId, sequence=$sequence, schemaVersion=$schemaVersion)"
}
