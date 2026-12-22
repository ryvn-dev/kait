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

@OptIn(ExperimentalSerializationApi::class, ExperimentalKaitApi::class)
internal object JsonSchema {
    fun from(descriptor: SerialDescriptor): JsonObject =
        schemaFor(descriptor, path = descriptor.serialName, stack = emptySet())

    fun objectRoot(descriptor: SerialDescriptor, what: String): JsonObject {
        val schema = try {
            from(descriptor)
        } catch (e: IllegalArgumentException) {
            throw KaitConfigurationException(
                "KAIT-E207",
                "$what has an unsupported schema root '${descriptor.serialName}': " +
                    "${e.message} Use a @Serializable data class with named fields.",
                e,
            )
        }
        val type = (schema["type"] as? JsonPrimitive)?.content
        if (type != "object") {
            throw KaitConfigurationException(
                "KAIT-E207",
                "$what must be a @Serializable data class (JSON object root), " +
                    "not '${descriptor.serialName}'. Wrap the value in a data class " +
                    "with named fields.",
            )
        }
        return schema
    }

    fun signature(descriptor: SerialDescriptor): String =
        signature(descriptor, seen = emptySet())

    private fun signature(descriptor: SerialDescriptor, seen: Set<String>): String {
        val nullableSuffix = if (descriptor.isNullable) "?" else ""
        val base = when (descriptor.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                if (descriptor.serialName in seen) {
                    descriptor.serialName
                } else {
                    val elements = (0 until descriptor.elementsCount).joinToString(",") { i ->
                        descriptor.getElementName(i) + ":" +
                            signature(
                                descriptor.getElementDescriptor(i),
                                seen + descriptor.serialName,
                            ) + descriptor.elementDescription(i)?.let { JsonPrimitive(it).toString() }.orEmpty()
                    }
                    "${descriptor.serialName}<$elements>"
                }
            }
            StructureKind.LIST ->
                "List<${signature(descriptor.getElementDescriptor(0), seen)}>"
            else -> descriptor.serialName
        }
        return base + nullableSuffix
    }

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
        if (descriptor.isInline) {
            return elementSchema(descriptor, 0, path, stack)
        }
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
                val descriptorSignature = signature(descriptor)
                if (descriptorSignature in stack) {
                    fail(
                        path,
                        "recursive type '${descriptor.serialName}' is not supported; " +
                            "use a bounded nested data class instead",
                    )
                }
                val nextStack = stack + descriptorSignature
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        for (i in 0 until descriptor.elementsCount) {
                            val name = descriptor.getElementName(i)
                            put(name, elementSchema(descriptor, i, "$path.$name", nextStack))
                        }
                    }
                    val required = (0 until descriptor.elementsCount)
                        .filter { !descriptor.isElementOptional(it) }
                        .map { descriptor.getElementName(it) }
                    put("required", JsonArray(required.map { JsonPrimitive(it) }))
                    put("additionalProperties", false)
                }
            }
            StructureKind.MAP -> fail(path, "maps are not supported; use a data class with named fields instead")
            is PolymorphicKind -> fail(path, "polymorphic types are not supported; use a concrete data class instead")
            else -> fail(path, "unsupported type kind '$kind' (${descriptor.serialName})")
        }
    }

    private fun elementSchema(descriptor: SerialDescriptor, index: Int, path: String, stack: Set<String>): JsonObject {
        val schema = schemaFor(descriptor.getElementDescriptor(index), path, stack)
        val description = descriptor.elementDescription(index) ?: return schema
        return JsonObject(schema + ("description" to JsonPrimitive(description)))
    }

    private fun SerialDescriptor.elementDescription(index: Int): String? =
        getElementAnnotations(index).filterIsInstance<Description>().firstOrNull()?.text

    private fun type(name: String): JsonObject = buildJsonObject { put("type", name) }

    private fun fail(path: String, reason: String): Nothing =
        throw IllegalArgumentException("Cannot generate JSON schema for '$path': $reason.")
}
