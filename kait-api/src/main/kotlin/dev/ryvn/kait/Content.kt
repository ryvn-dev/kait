@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * One extensible piece of message content beyond plain text, identified by a
 * stable [type] string and carried as a JSON [payload]. Third parties
 * implement this in their own code; unknown types round-trip as
 * [UnknownContentPart] and are never dropped. The interface, the built-in
 * [TextContentPart] and [UnknownContentPart], and the `{type, payload}`
 * envelope that [ContentPartSerializer] writes are stable; the helpers
 * [toJson] and [contentPartFromJson] are experimental.
 */
@Serializable(with = ContentPartSerializer::class)
public interface ContentPart {
    /** Stable wire name of this part kind, for example `image` or `acme.chart`. */
    public val type: String

    /** JSON payload of this part, without the type envelope. */
    public fun payload(): JsonObject
}

/** Plain-text content part; the text also stays in the message `text` field. A plain class, so a field can be added later. */
public class TextContentPart(
    /** Text carried by this part. */
    public val text: String,
) : ContentPart {
    override val type: String get() = "text"
    override fun payload(): JsonObject = buildJsonObject { put("text", text) }

    override fun equals(other: Any?): Boolean = other is TextContentPart && text == other.text

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = "TextContentPart(text=$text)"
}

/** A content part whose [type] this code does not know; preserved verbatim. */
public data class UnknownContentPart(
    /** Wire name of the unknown part kind, as received. */
    override val type: String,
    /** Raw JSON payload, preserved exactly as received; read it with [payload]. */
    private val payload: JsonObject,
) : ContentPart {
    override fun payload(): JsonObject = payload
}

/** Encodes this part as its `{type, payload}` wire envelope. */
@ExperimentalKaitApi
public fun ContentPart.toJson(): JsonObject = buildJsonObject {
    put("type", type)
    put("payload", payload())
}

/**
 * Decodes a `{type, payload}` envelope. A type present in [factories] is
 * rehydrated by its factory; any other type becomes [UnknownContentPart].
 * A malformed envelope fails loudly instead of dropping content.
 */
@ExperimentalKaitApi
public fun contentPartFromJson(
    envelope: JsonObject,
    factories: Map<String, (JsonObject) -> ContentPart> = emptyMap(),
): ContentPart {
    val type = envelope["type"]?.jsonPrimitive?.takeIf { it.isString }?.content
        ?: throw SerializationException(
            "Content part envelope needs a string \"type\": pass an object such as " +
                "{\"type\":\"image\",\"payload\":{...}} instead of $envelope.",
        )
    val payload = envelope["payload"]?.jsonObject
        ?: throw SerializationException(
            "Content part '$type' needs an object \"payload\": pass " +
                "{\"type\":\"$type\",\"payload\":{...}} instead of $envelope.",
        )
    return factories[type]?.invoke(payload) ?: when (type) {
        "text" -> TextContentPart(
            payload["text"]?.jsonPrimitive?.takeIf { it.isString }?.content
                ?: throw SerializationException(
                    "Text content part needs a string \"text\" payload field: pass " +
                        "{\"type\":\"text\",\"payload\":{\"text\":\"...\"}}.",
                ),
        )
        // A file part this version cannot read whole, as one with a field it does not know, stays as it was written.
        FileContentPart.TYPE -> runCatching { FileContentPart.fromPayload(payload) }.getOrNull()?.takeIf { it.payload() == payload }
            ?: UnknownContentPart(type, payload)
        else -> UnknownContentPart(type, payload)
    }
}

/** Serializer for [ContentPart] envelopes, used by `@Serializable` messages; unknown types decode as [UnknownContentPart]. JSON formats only: another format throws SerializationException. */
public object ContentPartSerializer : KSerializer<ContentPart> {
    override val descriptor: SerialDescriptor =
        buildClassSerialDescriptor("dev.ryvn.kait.ContentPart")

    override fun serialize(encoder: Encoder, value: ContentPart) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException(
                "ContentPart serializes to JSON only: use a JSON format for messages with parts.",
            )
        jsonEncoder.encodeJsonElement(value.toJson())
    }

    override fun deserialize(decoder: Decoder): ContentPart {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException(
                "ContentPart deserializes from JSON only: use a JSON format for messages with parts.",
            )
        return contentPartFromJson(jsonDecoder.decodeJsonElement().jsonObject)
    }
}
