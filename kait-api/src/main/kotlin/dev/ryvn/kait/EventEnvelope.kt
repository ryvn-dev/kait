@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** Experimental: encodes [event] as a schema version 2 envelope JSON object. */
@ExperimentalKaitApi
public fun encodeAgentEvent(event: AgentEvent): JsonObject = buildJsonObject {
    put("runId", event.runId)
    put("eventId", event.eventId)
    put("sequence", event.sequence)
    put("schemaVersion", 2)
    when (event) {
        is AgentEvent.Token -> {
            put("type", "token")
            put("text", event.text)
        }
        is AgentEvent.ToolStarted -> {
            put("type", "tool_started")
            put("id", event.id)
            put("name", event.name)
            put("arguments", event.arguments)
        }
        is AgentEvent.ToolFinished -> {
            put("type", "tool_finished")
            put("id", event.id)
            put("name", event.name)
            put("result", event.result)
            put("isError", event.isError)
            put("outcome", event.outcome.name)
        }
        is AgentEvent.Custom -> {
            put("type", "custom")
            put("customType", event.type)
            put("payload", event.payload)
        }
        is AgentEvent.Completed -> {
            put("type", "completed")
            put("text", event.text)
            put("finishReason", event.finishReason.name)
            put(
                "usage",
                buildJsonObject {
                    put("inputTokens", event.usage.inputTokens)
                    put("outputTokens", event.usage.outputTokens)
                },
            )
        }
    }
}

/**
 * Experimental: decodes an event envelope written by [encodeAgentEvent].
 * Schema version 1 payloads, which carry no envelope fields, decode with
 * empty run and event ids and sequence 0. A tool outcome this version does not
 * know, as a later one may write, decodes as [ToolCallOutcome.Unknown].
 */
@ExperimentalKaitApi
public fun decodeAgentEvent(envelope: JsonObject): AgentEvent {
    val schemaVersion = envelope["schemaVersion"]?.jsonPrimitive?.intOrNull ?: 1
    require(schemaVersion in 1..2) {
        "Unsupported AgentEvent schemaVersion $schemaVersion; this reader " +
            "supports versions 1 and 2. Upgrade Kait or send a version 2 payload."
    }
    val type = envelope["type"]?.jsonPrimitive?.contentOrNull
        ?: throw IllegalArgumentException(
            "AgentEvent payload has no \"type\" field; send an envelope " +
                "written by encodeAgentEvent.",
        )
    fun text(name: String): String =
        envelope[name]?.jsonPrimitive?.contentOrNull ?: ""
    val event: AgentEvent = when (type) {
        "token" -> AgentEvent.Token(text("text"))
        "tool_started" -> AgentEvent.ToolStarted(
            text("id"),
            text("name"),
            envelope["arguments"]?.jsonObject ?: JsonObject(emptyMap()),
        )
        "tool_finished" -> {
            val isError = envelope["isError"]?.jsonPrimitive?.contentOrNull == "true"
            AgentEvent.ToolFinished(
                text("id"),
                text("name"),
                text("result"),
                isError,
                when (val name = envelope["outcome"]?.jsonPrimitive?.contentOrNull) {
                    null -> if (isError) ToolCallOutcome.Failed else ToolCallOutcome.Completed
                    else -> ToolCallOutcome.entries.firstOrNull { it.name == name } ?: ToolCallOutcome.Unknown
                },
            )
        }
        "custom" -> AgentEvent.Custom(
            text("customType"),
            envelope["payload"]?.jsonObject ?: JsonObject(emptyMap()),
        )
        "completed" -> AgentEvent.Completed(
            text("text"),
            Usage(
                envelope["usage"]?.jsonObject?.get("inputTokens")
                    ?.jsonPrimitive?.intOrNull ?: 0,
                envelope["usage"]?.jsonObject?.get("outputTokens")
                    ?.jsonPrimitive?.intOrNull ?: 0,
            ),
            finishReasonOf(text("finishReason")),
        )
        else -> AgentEvent.Custom(type, envelope)
    }
    return event.withEnvelope(
        runId = text("runId"),
        eventId = text("eventId"),
        sequence = envelope["sequence"]?.jsonPrimitive?.longOrNull ?: 0,
        schemaVersion = schemaVersion,
    )
}

/**
 * Experimental, for runtime authors: stamps each event one run emits with
 * [runId], eventId `runId:sequence` and the next sequence number from 0.
 * Applications do not need it: agents stamp the events they stream.
 */
@ExperimentalKaitApi
public class AgentEventStamper(
    /** Id of the run whose events this stamper numbers; must not be blank. */
    public val runId: String,
) {
    private val next = java.util.concurrent.atomic.AtomicLong(0)

    init {
        require(runId.isNotBlank()) {
            "AgentEventStamper needs a non-blank runId: pass the id of the run that emits the events."
        }
    }

    /** Stamps a fresh [event] and returns it; an event that already carries a run id is refused. */
    public fun stamp(event: AgentEvent): AgentEvent {
        require(event.runId.isEmpty()) {
            "AgentEvent ${event.eventId} already belongs to run '${event.runId}'; " +
                "stamp a new event instead of restamping one an agent emitted."
        }
        return event.stamped(runId, next.getAndIncrement())
    }
}

private fun finishReasonOf(name: String): FinishReason = when (name) {
    "STOP", "Stop" -> FinishReason.Stop
    "TOOL_CALLS", "ToolCalls" -> FinishReason.ToolCalls
    "LENGTH", "Length" -> FinishReason.Length
    "CONTENT_FILTER", "ContentFilter" -> FinishReason.ContentFilter
    else -> FinishReason.Unknown
}
