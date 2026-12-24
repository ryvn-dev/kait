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
 * messages with those the model no longer sees, how its calls ended, and its counts, so a resumed turn goes on from them
 * and never counts from zero.
 */
internal class TurnProgress(
    val conversationId: String?,
    /** [historyMode] of the checkpointer the turn loaded its history with; null without a conversation. */
    val conversationMode: String?,
    val conversationVersion: Long?,
    val messages: List<Message>,
    /** The id of each of [messages], which it keeps when a hook makes the history shorter. */
    val messageIds: List<Int>,
    /** The ids of the messages an accepted answer replaces: a rejected answer and its feedback. */
    val discarded: List<Int>,
    val step: Int,
    val reasksUsed: Int,
    val inputTokens: Long,
    val outputTokens: Long,
    /** The names of completed calls that [settled] does not hold, from before a turn kept how its calls ended. */
    val keptToolCalls: List<String>,
    /** Provider attempts of the turn so far, the one about to be sent included. */
    val providerAttempts: Int,
    /** What the turn counted for each limit so far, by the limit's name. */
    val limits: Map<String, LimitCount>,
    /** How each call of the turn that ended did so, in the order the model made them. */
    val settled: List<SettledCall>,
    /** The first model step whose calls that ended are all in [settled]: 0 for a turn that kept them from its start. */
    val settledFrom: Int,
    /** The child run of each call that handed its work to one. */
    val children: List<ChildCall>,
) {
    private fun with(
        messages: List<Message> = this.messages,
        inputTokens: Long = this.inputTokens,
        outputTokens: Long = this.outputTokens,
        providerAttempts: Int = this.providerAttempts,
        limits: Map<String, LimitCount> = this.limits,
        settled: List<SettledCall> = this.settled,
        settledFrom: Int = this.settledFrom,
        children: List<ChildCall> = this.children,
    ): TurnProgress = TurnProgress(
        conversationId, conversationMode, conversationVersion, messages, messageIds, discarded, step, reasksUsed,
        inputTokens, outputTokens, keptToolCalls, providerAttempts, limits, settled, settledFrom, children,
    )

    /** This progress with what the turn did since, up to [now]: the tokens and attempts it spent and how its calls ended. */
    fun withSpent(now: TurnProgress): TurnProgress = with(
        inputTokens = now.inputTokens, outputTokens = now.outputTokens, providerAttempts = now.providerAttempts,
        settled = now.settled, children = now.children,
    )

    /** This progress with [messages], one for each of its own, and the calls [settled], in place of them. */
    fun withEnds(messages: List<Message>, settled: List<SettledCall>): TurnProgress = with(messages = messages, settled = settled)

    /** This progress of a turn of an earlier format, whose calls are kept from step [settledFrom] on, with its [children] and [limits]. */
    fun withCallsFrom(settledFrom: Int, children: List<ChildCall>, limits: Map<String, LimitCount>): TurnProgress =
        with(settledFrom = settledFrom, children = children, limits = limits)

    /** Writes this progress into the checkpoint object [into] is building. */
    fun encode(into: JsonObjectBuilder) {
        into.put("conversationId", conversationId)
        into.put("conversationMode", conversationMode)
        into.put("conversationVersion", conversationVersion)
        into.put("messages", encodeMessages(messages))
        into.put("messageIds", buildJsonArray { messageIds.forEach { add(JsonPrimitive(it)) } })
        into.put("discarded", buildJsonArray { discarded.forEach { add(JsonPrimitive(it)) } })
        into.put("step", step)
        into.put("reasksUsed", reasksUsed)
        into.put("inputTokens", inputTokens)
        into.put("outputTokens", outputTokens)
        if (keptToolCalls.isNotEmpty()) into.put("completedToolCalls", buildJsonArray { keptToolCalls.forEach { add(JsonPrimitive(it)) } })
        into.put("providerAttempts", providerAttempts)
        into.put("limits", buildJsonObject { for ((name, count) in limits.toSortedMap()) put(name, count.encode()) })
        into.put("settledFrom", settledFrom)
        into.put("settled", buildJsonArray { settled.forEach { add(it.encode()) } })
        into.put("children", buildJsonArray { children.forEach { add(it.encode()) } })
    }

    companion object {
        private val messageList = ListSerializer(Message.serializer())

        fun encodeMessages(messages: List<Message>): JsonElement = Json.encodeToJsonElement(messageList, messages)

        fun decodeMessages(value: JsonElement): List<Message> = Json.decodeFromJsonElement(messageList, value)

        /**
         * Reads the progress in checkpoint [fields] of turn format [format], throwing on any field missing, of the wrong
         * type or out of range. Before format 5 a message's id is its position, by which `discarded` named it; before
         * format 6 a turn kept the names of its completed calls in place of how they ended, and its counts under other names.
         */
        fun decode(fields: JsonObject, format: Int): TurnProgress {
            fun text(key: String): String? = when (val value = fields[key]) {
                null, JsonNull -> null
                is JsonPrimitive -> value.takeIf { it.isString }?.content ?: throw IllegalArgumentException("$key is not text")
                else -> throw IllegalArgumentException("$key is not text")
            }
            fun int(key: String): Int = fields.getValue(key).jsonPrimitive.int.also { require(it >= 0) { "$key is negative" } }
            val keepsEnds = format >= TurnCheckpoint.SETTLED_FORMAT
            val messages = decodeMessages(fields.getValue("messages"))
            val messageIds = if (format >= TurnCheckpoint.MESSAGE_IDS_FORMAT) {
                fields.getValue("messageIds").jsonArray.map { it.jsonPrimitive.int }
            } else {
                messages.indices.toList()
            }
            require(messageIds.size == messages.size && messageIds.toSet().size == messages.size) { "messageIds do not match the messages" }
            val names = if (keepsEnds) fields["completedToolCalls"] else fields.getValue("completedToolCalls")
            return TurnProgress(
                conversationId = text("conversationId"),
                conversationMode = text("conversationMode"),
                conversationVersion = fields["conversationVersion"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.long,
                messages = messages,
                messageIds = messageIds,
                discarded = fields.getValue("discarded").jsonArray.map { value ->
                    value.jsonPrimitive.int.also { require(it in messageIds) { "discarded message $it is not in the history" } }
                },
                step = int("step"),
                reasksUsed = int("reasksUsed"),
                inputTokens = fields.getValue("inputTokens").jsonPrimitive.long,
                outputTokens = fields.getValue("outputTokens").jsonPrimitive.long,
                keptToolCalls = names?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
                providerAttempts = int("providerAttempts"),
                limits = if (keepsEnds) {
                    fields.getValue("limits").jsonObject.mapValues { (_, count) -> LimitCount.decode(count.jsonObject) }
                } else {
                    limitCountsByName(
                        fields.getValue("limitCounts").jsonObject.mapValues { (_, value) ->
                            value.jsonPrimitive.int.also { require(it >= 0) { "a limit count is negative" } }
                        },
                    ).mapValues { (_, count) -> LimitCount(count.toLong()) }
                },
                settled = if (keepsEnds) {
                    fields.getValue("settled").jsonArray.map { SettledCall.decode(it.jsonObject) }
                        .also { calls -> require(calls.distinctBy { it.at }.size == calls.size) { "settled holds a call twice" } }
                } else {
                    emptyList()
                },
                settledFrom = int(if (keepsEnds) "settledFrom" else "step"),
                children = if (keepsEnds) fields.getValue("children").jsonArray.map { ChildCall.decode(it.jsonObject) } else emptyList(),
            )
        }
    }
}
