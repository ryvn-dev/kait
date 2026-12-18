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
    public val writes: Boolean = false,
    internal val hasAllow: Boolean = false,
    internal val hasIdempotencyKey: Boolean = false,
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

    @Suppress("DEPRECATION")
    @Deprecated("Use readTool for read-only tools or writeTool for tools that modify external state.")
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> tool(
        name: String,
        description: String,
        noinline handler: suspend (Input) -> String,
    ) {
        tool(name, description, serializer<Input>()) { input, _ -> handler(input) }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use readTool for read-only tools or writeTool for tools that modify external state.")
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> tool(
        name: String,
        description: String,
        noinline handler: suspend (Input, C) -> String,
    ) {
        tool(name, description, serializer<Input>(), handler)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use readTool for read-only tools or writeTool for tools that modify external state.")
    public inline fun <reified Input> tool(
        name: String,
        description: String,
        retry: ToolRetryPolicy,
        noinline handler: suspend (Input) -> String,
    ) {
        tool(name, description, serializer<Input>(), retry) { input, _ -> handler(input) }
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use readTool for read-only tools or writeTool for tools that modify external state.")
    public fun <Input> tool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        handler: suspend (Input, C) -> String,
    ) {
        tool(name, description, serializer, ToolRetryPolicy.Never, handler)
    }

    @Suppress("DEPRECATION")
    @Deprecated("Use readTool for read-only tools or writeTool for tools that modify external state.")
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
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        noinline allow: (suspend (Input, C) -> ToolDecision)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline handler: suspend (Input, C) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), allow, retry, handler)
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        noinline handler: suspend (Input) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), null, ToolRetryPolicy.Never) {
            input, _ -> handler(input)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        retry: ToolRetryPolicy,
        noinline handler: suspend (Input) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), null, retry) {
            input, _ -> handler(input)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: ((Input, C) -> String)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline handler: suspend (Input, C) -> String,
    ) {
        registerWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, retry,
        ) { input, context, _ -> handler(input, context) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: ((Input, C) -> String)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline handler: suspend (Input) -> String,
    ) {
        registerWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, retry,
        ) { input, _, _ -> handler(input) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: ((Input, C) -> String)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, retry, handler,
        )
    }

    @PublishedApi
    internal fun <Input> registerReadTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: (suspend (Input, C) -> ToolDecision)?,
        retry: ToolRetryPolicy,
        handler: suspend (Input, C) -> String,
    ) {
        require(name.isNotBlank()) { "Tool name must not be blank." }
        require(tools.none { it.name == name }) { "Duplicate tool name: '$name'." }
        val schema = JsonSchema.objectRoot(serializer.descriptor, "Tool '$name' input")
        tools += Tool(
            name, description, schema,
            hasAllow = allow != null,
            retry = retry,
            guard = allow?.let { check ->
                { arguments, context ->
                    val input = decodeToolInput(name, serializer, arguments)
                    @Suppress("UNCHECKED_CAST")
                    val decision = try {
                        check(input, context as C)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolDecision.Deny(
                            "allow check failed (${e.message ?: e.javaClass.simpleName}); " +
                                "tools fail closed",
                        )
                    }
                    when (decision) {
                        ToolDecision.Allow -> null
                        is ToolDecision.Deny -> ToolDeniedException(name, decision.reason)
                    }
                }
            },
        ) { arguments, context, _ ->
            @Suppress("UNCHECKED_CAST")
            handler(decodeToolInput(name, serializer, arguments), context as C)
        }
    }

    @PublishedApi
    internal fun <Input> registerWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: ((Input, C) -> String)?,
        retry: ToolRetryPolicy,
        handler: suspend (Input, C, String) -> String,
    ) {
        require(name.isNotBlank()) { "Tool name must not be blank." }
        require(tools.none { it.name == name }) { "Duplicate tool name: '$name'." }
        if (retry is ToolRetryPolicy.Transient && idempotencyKey == null) {
            throw KaitConfigurationException(
                "KAIT-E209",
                "Write tool '$name' declares tool retry without an " +
                    "idempotency key, so a retry could duplicate the write. " +
                    "Pass idempotencyKey = { input, context -> ... } returning " +
                    "a stable key, or use ToolRetryPolicy.Never.",
            )
        }
        val schema = JsonSchema.objectRoot(serializer.descriptor, "Tool '$name' input")
        register(
            Tool(
                name = name,
                description = description,
                parameters = schema,
                writes = true,
                hasAllow = true,
                hasIdempotencyKey = idempotencyKey != null,
                retry = retry,
                guard = { arguments, context ->
                    val input = decodeToolInput(name, serializer, arguments)
                    @Suppress("UNCHECKED_CAST")
                    val decision = try {
                        allow(input, context as C)
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        ToolDecision.Deny(
                            "allow check failed (${e.message ?: e.javaClass.simpleName}); " +
                                "write tools fail closed",
                        )
                    }
                    when (decision) {
                        ToolDecision.Allow -> null
                        is ToolDecision.Deny -> ToolDeniedException(name, decision.reason)
                    }
                },
                idempotencyKeyOf = idempotencyKey?.let { keyOf ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        keyOf(decodeToolInput(name, serializer, arguments), context as C)
                    }
                },
            ) { arguments, context, key ->
                @Suppress("UNCHECKED_CAST")
                handler(decodeToolInput(name, serializer, arguments), context as C, key)
            },
        )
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

internal fun <Input> decodeToolInput(
    name: String,
    serializer: KSerializer<Input>,
    arguments: JsonObject,
): Input = try {
    toolJson.decodeFromJsonElement(serializer, arguments)
} catch (e: Exception) {
    throw ToolException(name, "Could not parse arguments for tool '$name': ${e.message}", e)
}
