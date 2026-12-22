@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * How far a turn came, kept in every checkpoint past its start: the conversation it loaded and at which version, its
 * messages with those the model no longer sees, and its counts, so a resumed turn goes on from them and never counts
 * from zero.
 */
internal class TurnProgress(
    val conversationId: String?,
    /** [historyMode] of the checkpointer the turn loaded its history with; null without a conversation. */
    val conversationMode: String?,
    val conversationVersion: Long?,
    val messages: List<Message>,
    /** Indexes in [messages] of the ones an accepted answer replaces: a rejected answer and its feedback. */
    val discarded: List<Int>,
    val historySize: Int,
    val step: Int,
    val reasksUsed: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    val completedToolCalls: List<String>,
    /** Provider attempts of the turn so far, the one about to be sent included. */
    val providerAttempts: Int,
    /** The counts of the agent's limit middleware so far, by [limitCounters] key. */
    val limitCounts: Map<String, Int>,
) {
    /** This progress with what the turn spent since: [inputTokens], [outputTokens] and [providerAttempts] so far. */
    fun withSpent(inputTokens: Long, outputTokens: Long, providerAttempts: Int): TurnProgress = TurnProgress(
        conversationId, conversationMode, conversationVersion, messages, discarded, historySize, step, reasksUsed,
        inputTokens, outputTokens, completedToolCalls, providerAttempts, limitCounts,
    )

    /** Writes this progress into the checkpoint object [into] is building. */
    fun encode(into: JsonObjectBuilder) {
        into.put("conversationId", conversationId)
        into.put("conversationMode", conversationMode)
        into.put("conversationVersion", conversationVersion)
        into.put("messages", encodeMessages(messages))
        into.put("discarded", buildJsonArray { discarded.forEach { add(JsonPrimitive(it)) } })
        into.put("historySize", historySize)
        into.put("step", step)
        into.put("reasksUsed", reasksUsed)
        into.put("inputTokens", inputTokens)
        into.put("outputTokens", outputTokens)
        into.put("completedToolCalls", buildJsonArray { completedToolCalls.forEach { add(JsonPrimitive(it)) } })
        into.put("providerAttempts", providerAttempts)
        into.put("limitCounts", buildJsonObject { for ((key, count) in limitCounts.toSortedMap()) put(key, count) })
    }

    companion object {
        private val messageList = ListSerializer(Message.serializer())

        fun encodeMessages(messages: List<Message>): JsonElement = Json.encodeToJsonElement(messageList, messages)

        fun decodeMessages(value: JsonElement): List<Message> = Json.decodeFromJsonElement(messageList, value)

        /** Reads the progress in checkpoint [fields], throwing on any field missing, of the wrong type or out of range. */
        fun decode(fields: JsonObject): TurnProgress {
            fun text(key: String): String? = when (val value = fields[key]) {
                null, JsonNull -> null
                is JsonPrimitive -> value.takeIf { it.isString }?.content ?: throw IllegalArgumentException("$key is not text")
                else -> throw IllegalArgumentException("$key is not text")
            }
            fun int(key: String): Int = fields.getValue(key).jsonPrimitive.int.also { require(it >= 0) { "$key is negative" } }
            val messages = decodeMessages(fields.getValue("messages"))
            return TurnProgress(
                conversationId = text("conversationId"),
                conversationMode = text("conversationMode"),
                conversationVersion = fields["conversationVersion"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.long,
                messages = messages,
                discarded = fields.getValue("discarded").jsonArray.map { value ->
                    value.jsonPrimitive.int.also { require(it in messages.indices) { "discarded message $it is not in the history" } }
                },
                historySize = int("historySize").also { require(it <= messages.size) { "historySize is past the history" } },
                step = int("step"),
                reasksUsed = int("reasksUsed"),
                inputTokens = fields.getValue("inputTokens").jsonPrimitive.long,
                outputTokens = fields.getValue("outputTokens").jsonPrimitive.long,
                completedToolCalls = fields.getValue("completedToolCalls").jsonArray.map { it.jsonPrimitive.content },
                providerAttempts = int("providerAttempts"),
                limitCounts = fields.getValue("limitCounts").jsonObject.mapValues { (_, value) ->
                    value.jsonPrimitive.int.also { require(it >= 0) { "a limit count is negative" } }
                },
            )
        }
    }
}
