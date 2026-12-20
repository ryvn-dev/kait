package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import dev.ryvn.kait.ToolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Kait tool specs carry JSON schema; Koog 1.4.0 carries [ToolDescriptor]. Both directions, failing on what cannot be carried. */
public object KoogSchemas {
    private val nodeKeys = setOf("type", "description", "enum", "items", "properties", "required", "additionalProperties", "anyOf")

    /** JSON schema of a Koog [descriptor]'s parameters, for a Kait [ToolSpec]. */
    public fun toJsonSchema(descriptor: ToolDescriptor): JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            (descriptor.requiredParameters + descriptor.optionalParameters).forEach { put(it.name, schemaOf(it)) }
        }
        putJsonArray("required") { descriptor.requiredParameters.forEach { add(JsonPrimitive(it.name)) } }
    }

    /** Koog descriptor of a Kait [spec]; throws IllegalArgumentException naming the schema keyword Koog cannot carry. */
    public fun toDescriptor(spec: ToolSpec): ToolDescriptor {
        val root = spec.parameters
        val where = "tool '${spec.name}'"
        ensure(root["type"].string() == "object", where) { "the parameters schema root must have \"type\": \"object\"" }
        checkKeys(root, where)
        when (val extra = root["additionalProperties"]) {
            null -> Unit
            is JsonPrimitive -> ensure(extra.booleanOrNull == false, where) {
                "a root \"additionalProperties\" other than false has no ToolDescriptor field"
            }
            else -> fail(where, "a root \"additionalProperties\" schema has no ToolDescriptor field")
        }
        val required = requiredOf(root, where)
        val parameters = propertiesOf(root, where).map { (name, schema) -> parameter(name, schema, "$where.$name") }
        return ToolDescriptor(
            name = spec.name,
            description = spec.description,
            requiredParameters = parameters.filter { it.name in required },
            optionalParameters = parameters.filterNot { it.name in required },
        )
    }

    private fun schemaOf(parameter: ToolParameterDescriptor): JsonObject =
        withDescription(schemaOf(parameter.type), parameter.description)

    private fun schemaOf(type: ToolParameterType): JsonObject = when (type) {
        ToolParameterType.String -> typed("string")
        ToolParameterType.Integer -> typed("integer")
        ToolParameterType.Float -> typed("number")
        ToolParameterType.Boolean -> typed("boolean")
        ToolParameterType.Null -> typed("null")
        is ToolParameterType.Enum -> buildJsonObject {
            put("type", "string")
            putJsonArray("enum") { type.entries.forEach { add(JsonPrimitive(it)) } }
        }
        is ToolParameterType.List -> buildJsonObject {
            put("type", "array")
            put("items", schemaOf(type.itemsType))
        }
        is ToolParameterType.AnyOf -> buildJsonObject {
            putJsonArray("anyOf") { type.types.forEach { add(schemaOf(it)) } }
        }
        is ToolParameterType.Object -> buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { type.properties.forEach { put(it.name, schemaOf(it)) } }
            putJsonArray("required") { type.requiredProperties.forEach { add(JsonPrimitive(it)) } }
            val extraType = type.additionalPropertiesType
            when {
                extraType != null -> put("additionalProperties", schemaOf(extraType))
                type.additionalProperties != null -> put("additionalProperties", type.additionalProperties)
            }
        }
    }

    private fun parameter(name: String, schema: JsonElement, where: String): ToolParameterDescriptor {
        val node = schema as? JsonObject ?: fail(where, "a property schema must be a JSON object")
        return ToolParameterDescriptor(name, node["description"].string().orEmpty(), typeOf(node, where))
    }

    private fun typeOf(node: JsonObject, where: String): ToolParameterType {
        checkKeys(node, where)
        node["anyOf"]?.let { anyOf ->
            val options = anyOf as? JsonArray ?: fail(where, "\"anyOf\" must be an array")
            return ToolParameterType.AnyOf(options.map { parameter("", it, where) }.toTypedArray())
        }
        return when (val type = node["type"].string()) {
            "string" -> node["enum"]?.let { entries ->
                val values = (entries as? JsonArray)?.map { it.string() ?: fail(where, "\"enum\" entries must be strings") }
                    ?: fail(where, "\"enum\" must be an array")
                ToolParameterType.Enum(values.toTypedArray())
            } ?: ToolParameterType.String
            "integer" -> ToolParameterType.Integer
            "number" -> ToolParameterType.Float
            "boolean" -> ToolParameterType.Boolean
            "null" -> ToolParameterType.Null
            "array" -> ToolParameterType.List(
                typeOf(node["items"] as? JsonObject ?: fail(where, "an array needs an \"items\" schema"), "$where[]"),
            )
            "object" -> {
                val extra = node["additionalProperties"]
                ToolParameterType.Object(
                    properties = propertiesOf(node, where).map { (name, schema) -> parameter(name, schema, "$where.$name") },
                    requiredProperties = requiredOf(node, where).toList(),
                    additionalProperties = (extra as? JsonPrimitive)?.booleanOrNull ?: extra?.let { true },
                    additionalPropertiesType = (extra as? JsonObject)?.let { typeOf(it, "$where{}") },
                )
            }
            else -> fail(where, "\"type\": ${node["type"]} has no ToolParameterType; use a single JSON type name")
        }
    }

    private fun propertiesOf(node: JsonObject, where: String): Map<String, JsonElement> =
        when (val properties = node["properties"]) {
            null -> emptyMap()
            is JsonObject -> properties
            else -> fail(where, "\"properties\" must be an object")
        }

    private fun requiredOf(node: JsonObject, where: String): Set<String> =
        when (val required = node["required"]) {
            null -> emptySet()
            is JsonArray -> required.map { it.string() ?: fail(where, "\"required\" entries must be strings") }.toSet()
            else -> fail(where, "\"required\" must be an array")
        }

    private fun checkKeys(node: JsonObject, where: String) {
        val unsupported = node.keys - nodeKeys
        if (unsupported.isNotEmpty()) {
            fail(where, "schema keywords ${unsupported.sorted()} have no ToolDescriptor field in Koog 1.4.0")
        }
    }

    private fun withDescription(schema: JsonObject, description: String): JsonObject =
        if (description.isEmpty()) schema else JsonObject(schema + ("description" to JsonPrimitive(description)))

    private fun typed(name: String): JsonObject = buildJsonObject { put("type", name) }

    private fun JsonElement?.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private inline fun ensure(condition: Boolean, where: String, reason: () -> String) {
        if (!condition) fail(where, reason())
    }

    private fun fail(where: String, reason: String): Nothing =
        throw IllegalArgumentException(
            "Cannot offer $where to Koog: $reason. Use a schema made of objects, arrays, strings, string enums, " +
                "integers, numbers, booleans and anyOf, such as Kait generates for a @Serializable data class.",
        )
}
