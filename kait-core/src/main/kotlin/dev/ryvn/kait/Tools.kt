package dev.ryvn.kait

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

public sealed interface ToolRetryPolicy {
    public data object Never : ToolRetryPolicy

    public data class Transient(
        public val maxAttempts: Int = 3,
        public val initialBackoff: Duration = 200.milliseconds,
    ) : ToolRetryPolicy {
        init {
            require(maxAttempts > 1) {
                "ToolRetryPolicy.Transient maxAttempts must exceed 1; " +
                    "use ToolRetryPolicy.Never for a single attempt."
            }
        }
    }
}

public data class ToolResult(
    public val toolCallId: String,
    public val text: String,
    public val isError: Boolean = false,
    public val outcome: ToolCallOutcome =
        if (isError) ToolCallOutcome.Failed else ToolCallOutcome.Completed,
)

public class Tool internal constructor(
    public val name: String,
    public val description: String,
    public val parameters: JsonObject,
    public val capability: CapabilityMetadata = CapabilityMetadata(),
    public val retry: ToolRetryPolicy = ToolRetryPolicy.Never,
    internal val guard: (suspend (JsonObject, Any?) -> KaitException?)? = null,
    internal val idempotencyKeyOf: ((JsonObject, Any?) -> String)? = null,
    internal val execute: suspend (JsonObject, Any?, String) -> String,
) {
    public val spec: ToolSpec = ToolSpec(name, description, parameters)
}

public data class ToolCallRequest(
    public val call: ToolCall,
    public val tool: Tool,
    public val runId: String = "",
    public val declaredIdempotencyKey: String? = null,
) {
    public val name: String get() = call.name
    public val arguments: JsonObject get() = call.arguments
    public val idempotencyKey: String
        get() = declaredIdempotencyKey ?: "$runId:${call.id}"
}

@DslMarker
public annotation class KaitDsl

@KaitDsl
public class ToolsBuilder<C> public constructor() {
    internal val tools: MutableList<Tool> = mutableListOf()

    public fun build(): List<Tool> = tools.toList()

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> tool(
        name: String,
        description: String,
        noinline handler: suspend (Input) -> String,
    ) {
        tool(name, description, serializer<Input>()) { input, _ -> handler(input) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> tool(
        name: String,
        description: String,
        noinline handler: suspend (Input, C) -> String,
    ) {
        tool(name, description, serializer<Input>(), handler)
    }

    public inline fun <reified Input> tool(
        name: String,
        description: String,
        retry: ToolRetryPolicy,
        noinline handler: suspend (Input) -> String,
    ) {
        tool(name, description, serializer<Input>(), retry) { input, _ -> handler(input) }
    }

    public fun <Input> tool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        handler: suspend (Input, C) -> String,
    ) {
        tool(name, description, serializer, ToolRetryPolicy.Never, handler)
    }

    public fun <Input> tool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        retry: ToolRetryPolicy,
        handler: suspend (Input, C) -> String,
    ) {
        require(name.isNotBlank()) { "Tool name must not be blank." }
        require(tools.none { it.name == name }) { "Duplicate tool name: '$name'." }
        val schema = JsonSchema.objectRoot(serializer.descriptor, "Tool '$name' input")
        tools += Tool(name, description, schema, retry = retry) { arguments, context, _ ->
            val input = try {
                toolJson.decodeFromJsonElement(serializer, arguments)
            } catch (e: Exception) {
                throw ToolException(name, "Could not parse arguments for tool '$name': ${e.message}", e)
            }
            @Suppress("UNCHECKED_CAST")
            handler(input, context as C)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> capability(
        name: String,
        description: String,
        noinline block: CapabilityBuilder<C, Input>.() -> Unit,
    ) {
        registerCapability(name, description, serializer<Input>(), block)
    }

    public fun add(tool: Tool) {
        register(tool)
    }

    internal fun register(tool: Tool) {
        require(tool.name.isNotBlank()) { "Tool name must not be blank." }
        require(tools.none { it.name == tool.name }) { "Duplicate tool name: '${tool.name}'." }
        tools += tool
    }
}

internal val toolJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
}
