package dev.ryvn.kait

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

@OptIn(ExperimentalSerializationApi::class)
internal object JsonSchema {
    fun from(descriptor: SerialDescriptor): JsonObject =
        schemaFor(descriptor, path = descriptor.serialName, stack = emptySet())

    private fun schemaFor(descriptor: SerialDescriptor, path: String, stack: Set<String>): JsonObject {
        val base = baseSchemaFor(descriptor, path, stack)
        if (!descriptor.isNullable) return base
        return buildJsonObject {
            putJsonArray("anyOf") {
                add(base)
                add(buildJsonObject { put("type", "null") })
            }
        }
    }

    private fun baseSchemaFor(descriptor: SerialDescriptor, path: String, stack: Set<String>): JsonObject {
        return when (val kind = descriptor.kind) {
            PrimitiveKind.STRING, PrimitiveKind.CHAR -> type("string")
            PrimitiveKind.INT, PrimitiveKind.LONG, PrimitiveKind.SHORT, PrimitiveKind.BYTE -> type("integer")
            PrimitiveKind.DOUBLE, PrimitiveKind.FLOAT -> type("number")
            PrimitiveKind.BOOLEAN -> type("boolean")
            SerialKind.ENUM -> buildJsonObject {
                put("type", "string")
                putJsonArray("enum") {
                    for (i in 0 until descriptor.elementsCount) {
                        add(JsonPrimitive(descriptor.getElementName(i)))
                    }
                }
            }
            StructureKind.LIST -> buildJsonObject {
                put("type", "array")
                put("items", schemaFor(descriptor.getElementDescriptor(0), "$path[]", stack))
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                if (descriptor.serialName in stack) {
                    fail(path, "recursive type '${descriptor.serialName}' is not supported")
                }
                val nextStack = stack + descriptor.serialName
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        for (i in 0 until descriptor.elementsCount) {
                            val name = descriptor.getElementName(i)
                            put(name, schemaFor(descriptor.getElementDescriptor(i), "$path.$name", nextStack))
                        }
                    }
                    val required = (0 until descriptor.elementsCount)
                        .filter { !descriptor.isElementOptional(it) }
                        .map { descriptor.getElementName(it) }
                    put("required", JsonArray(required.map { JsonPrimitive(it) }))
                    put("additionalProperties", false)
                }
            }
            StructureKind.MAP -> fail(path, "maps are not supported; use a data class instead")
            is PolymorphicKind -> fail(path, "polymorphic types are not supported")
            else -> fail(path, "unsupported type kind '$kind' (${descriptor.serialName})")
        }
    }

    private fun type(name: String): JsonObject = buildJsonObject { put("type", name) }

    private fun fail(path: String, reason: String): Nothing =
        throw IllegalArgumentException("Cannot generate JSON schema for '$path': $reason.")
}
