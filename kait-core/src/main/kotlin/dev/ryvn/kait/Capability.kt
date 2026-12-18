package dev.ryvn.kait

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

public enum class ToolEffect {
    Read,
    Write,
}

public enum class Approval {
    NotRequired,
    Required,
}

public data class CapabilityMetadata(
    public val effect: ToolEffect = ToolEffect.Read,
    public val hasAuthorization: Boolean = false,
    public val approval: Approval = Approval.NotRequired,
    public val hasApprovalHandler: Boolean = false,
    public val hasIdempotencyKey: Boolean = false,
    public val retryMaxAttempts: Int = 1,
)

@KaitDsl
public class CapabilityBuilder<C, Input> internal constructor(
    private val name: String,
) {
    public var effect: ToolEffect = ToolEffect.Write

    public var approval: Approval = Approval.NotRequired

    public var retry: ToolRetryPolicy = ToolRetryPolicy.Never

    internal var authorizationCheck: (suspend (Input, C) -> Boolean)? = null
    internal var approvalCheck: (suspend (Input, C) -> Boolean)? = null
    internal var idempotencyKeyOf: ((Input, C) -> String)? = null
    internal var executeBlock: (suspend (Input, C, String) -> String)? = null

    public fun authorization(check: suspend (Input, C) -> Boolean) {
        authorizationCheck = check
    }

    public fun authorization(check: suspend (Input) -> Boolean) {
        authorizationCheck = { input, _ -> check(input) }
    }

    public fun approve(check: suspend (Input, C) -> Boolean) {
        approvalCheck = check
    }

    public fun approve(check: suspend (Input) -> Boolean) {
        approvalCheck = { input, _ -> check(input) }
    }

    public fun idempotencyKey(keyOf: (Input) -> String) {
        idempotencyKeyOf = { input, _ -> keyOf(input) }
    }

    public fun idempotencyKey(keyOf: (Input, C) -> String) {
        idempotencyKeyOf = keyOf
    }

    public fun execute(block: suspend (Input, C, String) -> String) {
        executeBlock = block
    }

    public fun execute(block: suspend (Input, C) -> String) {
        executeBlock = { input, context, _ -> block(input, context) }
    }

    public fun execute(block: suspend (Input) -> String) {
        executeBlock = { input, _, _ -> block(input) }
    }

    internal fun validate() {
        if (executeBlock == null) {
            throw KaitConfigurationException(
                "KAIT-E205",
                "Capability '$name' has no execute block. " +
                    "Add execute { input -> ... } inside capability(\"$name\", ...).",
            )
        }
        if (effect == ToolEffect.Write && authorizationCheck == null) {
            throw KaitConfigurationException(
                "KAIT-E203",
                "Write capability '$name' requires an authorization policy. " +
                    "Add authorization { input, context -> ... }, or set " +
                    "effect = ToolEffect.Read if it never modifies external state.",
            )
        }
        if (effect == ToolEffect.Write &&
            retry is ToolRetryPolicy.Transient && idempotencyKeyOf == null
        ) {
            throw KaitConfigurationException(
                "KAIT-E209",
                "Write capability '$name' declares tool retry without an " +
                    "idempotency key, so a retry could duplicate the write. " +
                    "Add idempotencyKey { input, context -> ... } returning " +
                    "a stable key, or set retry = ToolRetryPolicy.Never.",
            )
        }
        if (effect == ToolEffect.Write && idempotencyKeyOf == null) {
            throw KaitConfigurationException(
                "KAIT-E204",
                "Write capability '$name' requires an idempotency declaration. " +
                    "Add idempotencyKey { input -> ... } returning a stable key " +
                    "for the same logical write, so retries cannot duplicate it.",
            )
        }
        if (approval == Approval.Required && approvalCheck == null) {
            throw KaitConfigurationException(
                "KAIT-E206",
                "Capability '$name' declares approval = Approval.Required but " +
                    "has no approval handler. Add approve { input, context -> ... }, " +
                    "or set approval = Approval.NotRequired.",
            )
        }
    }
}

@PublishedApi
internal fun <C, Input> ToolsBuilder<C>.registerCapability(
    name: String,
    description: String,
    serializer: KSerializer<Input>,
    block: CapabilityBuilder<C, Input>.() -> Unit,
) {
    val builder = CapabilityBuilder<C, Input>(name).apply(block)
    builder.validate()
    val schema = JsonSchema.objectRoot(serializer.descriptor, "Capability '$name' input")
    fun decode(arguments: kotlinx.serialization.json.JsonObject): Input = try {
        toolJson.decodeFromJsonElement(serializer, arguments)
    } catch (e: Exception) {
        throw ToolException(name, "Could not parse arguments for tool '$name': ${e.message}", e)
    }
    val authorization = builder.authorizationCheck
    val approve = builder.approvalCheck
    val keyOf = builder.idempotencyKeyOf
    val execute = builder.executeBlock!!
    register(
        Tool(
            name = name,
            description = description,
            parameters = schema,
            capability = CapabilityMetadata(
                effect = builder.effect,
                hasAuthorization = authorization != null,
                approval = builder.approval,
                hasApprovalHandler = approve != null,
                hasIdempotencyKey = keyOf != null,
                retryMaxAttempts =
                    (builder.retry as? ToolRetryPolicy.Transient)?.maxAttempts ?: 1,
            ),
            retry = builder.retry,
            guard = { arguments, context ->
                val input = decode(arguments)
                @Suppress("UNCHECKED_CAST")
                val typedContext = context as C
                when {
                    authorization != null && !authorization(input, typedContext) ->
                        ToolAuthorizationException(name)
                    approve != null && !approve(input, typedContext) ->
                        ToolApprovalDeniedException(name)
                    else -> null
                }
            },
            idempotencyKeyOf = keyOf?.let { key ->
                { arguments, context ->
                    @Suppress("UNCHECKED_CAST")
                    key(decode(arguments), context as C)
                }
            },
        ) { arguments, context, key ->
            @Suppress("UNCHECKED_CAST")
            execute(decode(arguments), context as C, key)
        },
    )
}
