@file:OptIn(ExperimentalSerializationApi::class)

package dev.ryvn.kait

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral

/**
 * A tool call's arguments as JSON, each number as it was written: [canonicalArgumentsHash] and so an approval is bound to
 * that spelling. The serializer of [JsonObject] writes a number as the Long or Double it reads as, 19.90 as 19.9.
 */
internal object ToolArgumentsSerializer : KSerializer<JsonObject> {
    private val json = JsonObject.serializer()

    override val descriptor: SerialDescriptor get() = json.descriptor

    override fun serialize(encoder: Encoder, value: JsonObject) = json.serialize(encoder, JsonObject(value.mapValues { asWritten(it.value) }))

    override fun deserialize(decoder: Decoder): JsonObject = json.deserialize(decoder)

    private fun asWritten(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { asWritten(it.value) })
        is JsonArray -> JsonArray(element.map(::asWritten))
        is JsonPrimitive -> if (element.isString || element is JsonNull) element else JsonUnquotedLiteral(element.content)
    }
}
