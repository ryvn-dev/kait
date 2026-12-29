@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.reflect.typeOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** Whether a failed tool call may be retried. */
public sealed interface ToolRetryPolicy {
    /** Single attempt only; the default. */
    public data object Never : ToolRetryPolicy

    /**
     * Retry failures up to [maxAttempts] with jittered exponential backoff, reusing the call's idempotency key on every attempt.
     * A write tool needs a key function for this policy, not [WriteRepeat.NewWrite] (KAIT-E209). Denials, configuration errors,
     * argument errors, an [UnknownToolOutcomeException] the handler throws, cancellation and fatal JVM errors
     * are never retried. A write whose last attempt failed with anything but a [ToolException], or whose earlier
     * attempt did, ends [ToolCallOutcome.Unknown] (KAIT-E123): a [ToolException] says only that its own attempt did
     * nothing. A plain class: changed copies come from the `with` functions.
     */
    public class Transient(
        /** Maximum attempts including the first; default 3. A value of 1 or less throws IllegalArgumentException. */
        public val maxAttempts: Int = 3,
        /**
         * First retry delay before jitter; default 200 milliseconds. The delay doubles with each retry up to 5 seconds,
         * or up to this value when it is longer, and each wait is drawn evenly from the upper half of that window,
         * so the first is 100 to 200 milliseconds by default. A wait that would outlive the run is not started: the call
         * ends with its last failure. Must be positive and finite (else KAIT-E214).
         */
        public val initialBackoff: Duration = 200.milliseconds,
    ) : ToolRetryPolicy {
        init {
            require(maxAttempts > 1) {
                "ToolRetryPolicy.Transient maxAttempts must exceed 1; " +
                    "use ToolRetryPolicy.Never for a single attempt."
            }
            if (!initialBackoff.isPositive() || initialBackoff.isInfinite()) {
                throw KaitConfigurationException(
                    "KAIT-E214",
                    "ToolRetryPolicy.Transient initialBackoff must be positive and finite, but was $initialBackoff, so the " +
                        "policy was not built. Pass a first wait such as 200.milliseconds.",
                )
            }
        }

        /** Returns a copy with [maxAttempts] replaced; 1 or less throws IllegalArgumentException. */
        public fun withMaxAttempts(maxAttempts: Int): Transient = Transient(maxAttempts, initialBackoff)

        /** Returns a copy with [initialBackoff] replaced; one that is not positive and finite fails with KAIT-E214. */
        public fun withInitialBackoff(initialBackoff: Duration): Transient = Transient(maxAttempts, initialBackoff)

        override fun equals(other: Any?): Boolean =
            other is Transient && maxAttempts == other.maxAttempts && initialBackoff == other.initialBackoff

        override fun hashCode(): Int = listOf(maxAttempts, initialBackoff).hashCode()

        override fun toString(): String = "Transient(maxAttempts=$maxAttempts, initialBackoff=$initialBackoff)"
    }
}

/**
 * What a tool call returned, as `wrapToolCall` middleware sees and may rewrite it: content, error flag, and terminal
 * [outcome]. The agent stores it in history as a [Message.ToolOutput], which keeps the text, the parts and the error flag
 * but not the outcome. Changed copies come from the `with` functions.
 */
public class ToolResult private constructor(
    /** Id of the tool call this result answers. */
    public val toolCallId: String,
    /**
     * Experimental: all the tool returned: the [text], the parts beside it, the artifacts only the application reads and
     * where the rest is. For a handler that returns a string it holds the text alone.
     */
    @ExperimentalKaitApi
    public val content: ToolContent,
    /** True when this result or event represents a failure. */
    public val isError: Boolean,
    /** Terminal outcome: `Failed` when [isError], else `Completed`, unless [withOutcome] set another. */
    public val outcome: ToolCallOutcome,
) {
    /** Result whose [outcome] is `Failed` when [isError], else `Completed`; set another with [withOutcome]. */
    public constructor(toolCallId: String, text: String, isError: Boolean = false) : this(
        toolCallId, ToolContent(text), isError, derivedOutcome(isError),
    )

    /** Result text the model reads, or the error feedback when [isError]. */
    public val text: String get() = content.text

    /** Returns a copy answering [toolCallId]. */
    public fun withToolCallId(toolCallId: String): ToolResult = ToolResult(toolCallId, content, isError, outcome)

    /** Returns a copy with [text] replaced and the rest of the content kept. */
    public fun withText(text: String): ToolResult = ToolResult(toolCallId, content.withText(text), isError, outcome)

    /** Experimental: returns a copy with [content], and so the [text], replaced. */
    @ExperimentalKaitApi
    public fun withContent(content: ToolContent): ToolResult = ToolResult(toolCallId, content, isError, outcome)

    /**
     * Returns a copy with [isError] replaced. An [outcome] derived from the old [isError] (`Completed` or `Failed`)
     * is derived again from the new one; any other outcome, such as `Unknown` or `Rejected`, is kept.
     */
    public fun withIsError(isError: Boolean): ToolResult =
        ToolResult(toolCallId, content, isError, if (outcome == derivedOutcome(this.isError)) derivedOutcome(isError) else outcome)

    /** Returns a copy with [outcome] replaced. */
    public fun withOutcome(outcome: ToolCallOutcome): ToolResult = ToolResult(toolCallId, content, isError, outcome)

    override fun equals(other: Any?): Boolean =
        other is ToolResult &&
            toolCallId == other.toolCallId &&
            content == other.content &&
            isError == other.isError &&
            outcome == other.outcome

    override fun hashCode(): Int = listOf(toolCallId, content, isError, outcome).hashCode()

    override fun toString(): String =
        "ToolResult(toolCallId=$toolCallId, content=$content, isError=$isError, outcome=$outcome)"
}

internal fun derivedOutcome(isError: Boolean): ToolCallOutcome =
    if (isError) ToolCallOutcome.Failed else ToolCallOutcome.Completed

/**
 * What a repeated call of a write tool with no `idempotencyKey` function is, passed as `repeat` to the `writeTool` and
 * `externalTool` overloads that take it in place of the key function.
 */
public sealed interface WriteRepeat {
    /**
     * The explicit opt-out for a write tool's key function: no key is derived from the call, so a repeated call
     * reaches the other system as a new write. Kait keys each call itself: by its operation id in a run
     * (`runId:step:index`, a new run id for every `invoke` and `stream`, so a client retry of a turn writes again;
     * `runId:<step id>@<version>:step:index` inside a durable step), by a new random key through [ManagedTool].
     */
    public data object NewWrite : WriteRepeat
}

/**
 * Experimental: where a tool comes from, as the agent manifest says it for each tool. Kait sees the arguments and the
 * answer of any call; the origin says whose code is between them.
 */
@ExperimentalKaitApi
public enum class ToolOrigin {
    /** Declared with `readTool`, `writeTool` or `childAgent`: the handler is the application's own code. */
    Kait,

    /** Imported from an MCP server, which carries out the call. */
    Mcp,

    /** Declared with `externalTool`: a schema and a handler that another library or the application wrote. */
    External,
}

/** A registered tool: schema, write flag, retry policy, and gated handler. */
public class Tool internal constructor(
    /** Name the model calls this tool by. */
    public val name: String,
    /** Description shown to the model. */
    public val description: String,
    /** JSON schema object describing tool arguments. */
    public val parameters: JsonObject,
    /** True when the tool modifies external state and requires an allow check. */
    public val writes: Boolean = false,
    internal val hasAllow: Boolean = false,
    internal val hasIdempotencyKey: Boolean = false,
    /** Retry policy for transient tool failures; default Never. */
    public val retry: ToolRetryPolicy = ToolRetryPolicy.Never,
    /** True when write calls may run in parallel with other parallel writes; default false. */
    public val parallel: Boolean = false,
    private val declaredTimeout: Any? = null,
    internal val guard: (suspend (JsonObject, Any?) -> KaitException?)? = null,
    internal val idempotencyKeyOf: ((JsonObject, Any?) -> String)? = null,
    internal val approvalInputs: ((JsonObject, Any?) -> ApprovalInputs)? = null,
    internal val approvalReason: ((JsonObject, List<JsonObject>) -> String)? = null,
    private val declaredApproval: Any? = null,
    internal val decodes: ((JsonObject) -> Unit)? = null,
    private val declaredOrigin: Any? = null,
    private val declaredLimits: List<Any> = emptyList(),
    private val claims: ((JsonObject, Any?) -> List<Any>)? = null,
    internal val execute: suspend (JsonObject, Any?, String) -> ToolContent,
) {
    /** Model-facing spec derived from name, description, and parameters. */
    public val spec: ToolSpec = ToolSpec(name, description, parameters)

    /** Experimental: the person's approval every call of this tool needs before it runs, or null for a tool that needs none. */
    @ExperimentalKaitApi
    public val approval: ToolApproval<*, *>? get() = declaredApproval as ToolApproval<*, *>?

    /** Experimental: the limits on what this tool's calls come to over every run, in the order declared; empty for a tool with none. */
    @ExperimentalKaitApi
    public val limits: List<ToolLimit<*, *>> get() = declaredLimits.map { it as ToolLimit<*, *> }

    /** Experimental: the bound on each run of this tool's handler, or null to use the agent's `toolCallTimeout`. */
    @ExperimentalKaitApi
    public val timeout: Duration? get() = declaredTimeout as Duration?

    /** Experimental: where this tool comes from, as the agent manifest names it. It changes nothing about a call. */
    @ExperimentalKaitApi
    public val origin: ToolOrigin get() = declaredOrigin as ToolOrigin? ?: ToolOrigin.Kait

    /**
     * Experimental: this tool with [origin] replaced and everything else as it was, for a library that builds tools with
     * `externalTool` and knows better where they come from.
     */
    @ExperimentalKaitApi
    public fun withOrigin(origin: ToolOrigin): Tool = Tool(
        name, description, parameters, writes, hasAllow, hasIdempotencyKey, retry, parallel, declaredTimeout, guard,
        idempotencyKeyOf, approvalInputs, approvalReason, declaredApproval, decodes, origin, declaredLimits, claims, execute,
    )

    /**
     * Experimental: the tool's own allow check and declared idempotency key, as the loop gate runs them; only
     * [ToolAdmission.Admitted] can run the handler. The agent's restrictTools rules are not part of it, and a key
     * the tool does not declare is left to the caller. A tool declared with an [approval] is never admitted here:
     * once its checks pass it returns [ToolAdmission.NeedsApproval], which runs nothing until it is given an approval
     * that permits exactly this call. A call whose [limits] get a key no store keeps is denied (KAIT-E250).
     * Arguments over 1048576 characters or 64 levels of nesting are denied (KAIT-E142).
     * In the block of a [KaitRunScope.readStep] a write is denied before its allow check is asked (KAIT-E146).
     */
    @ExperimentalKaitApi
    public suspend fun admit(arguments: JsonObject, context: Any?): ToolAdmission {
        writeRefusal(this)?.let { return ToolAdmission.Denied(it) }
        argumentsOverLimit(arguments)?.let {
            return ToolAdmission.Denied(ToolException(name, "Tool '$name' was not run: the call has $it. Send smaller arguments."))
        }
        try {
            guard?.invoke(arguments, context)?.let { return ToolAdmission.Denied(it) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ToolException) {
            return ToolAdmission.Denied(e)
        }
        val declaredKey = try {
            idempotencyKeyOf?.invoke(arguments, context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ToolException) {
            return ToolAdmission.Denied(e)
        } catch (e: Exception) {
            return ToolAdmission.Denied(ToolException(name, withheldToolFailure(name, "could not derive its idempotency key"), e))
        }
        if (declaredKey != null && declaredKey.isBlank()) {
            return ToolAdmission.Denied(
                KaitConfigurationException(
                    "KAIT-E118",
                    "Write tool '$name' produced a blank idempotency " +
                        "key, so it was not executed. Return a stable, non-blank " +
                        "key from idempotencyKey { input, context -> ... } for " +
                        "the same logical write.",
                ),
            )
        }
        val counted = try {
            claims?.invoke(arguments, context).orEmpty().map { it as LimitClaim }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ToolException) {
            return ToolAdmission.Denied(e)
        } catch (e: KaitConfigurationException) {
            return ToolAdmission.Denied(e)
        } catch (e: Exception) {
            return ToolAdmission.Denied(ToolException(name, withheldToolFailure(name, "could not derive what this call counts toward its limits"), e))
        }
        val inputsOf = approvalInputs
            ?: return ToolAdmission.Admitted(arguments, declaredKey, this, counted) { key -> execute(arguments, context, key) }
        val inputs = try {
            inputsOf(arguments, context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: ToolException) {
            return ToolAdmission.Denied(e)
        } catch (e: Exception) {
            return ToolAdmission.Denied(ToolException(name, withheldToolFailure(name, "could not derive the approval binding of this call"), e))
        }
        return ToolAdmission.NeedsApproval(this, context, arguments, declaredKey, inputs, counted)
    }
}

/**
 * The principal, tenant and domain version a tool's approval binds one call to, derived from its input and context, and
 * the tool's [onlyWhen] condition on that call and the turn's earlier ones, null when every call needs a person.
 */
internal class ApprovalInputs(
    val principal: String,
    val tenant: String,
    val domainVersion: String,
    val onlyWhen: (suspend (List<JsonObject>) -> Boolean)?,
)

/**
 * A tool's `onlyWhen`: [asks] says of a call, its context and the turn's earlier calls of the tool whether it needs a
 * person. [because] tells the person why, from the call and those earlier ones; null for a condition on the call alone,
 * which gets no earlier calls.
 */
internal class ApprovalCondition<Input, C>(
    val asks: suspend (Input, C, List<Input>) -> Boolean,
    val because: ((Input, List<Input>) -> String)?,
)

/**
 * Experimental: how a write tool's calls are approved by a person, declared with `requireApproval(...)` and passed to
 * `writeTool(..., approval = ...)` or `externalTool(..., approval = ...)`. A call of such a tool runs only after an
 * approval of exactly that call: the same run, tool call, tool, arguments, principal, tenant and domain version; with
 * `onlyWhen`, a turn asks only for the calls the condition is true for. Only Kait creates it.
 */
@ExperimentalKaitApi
public class ToolApproval<Input, C> internal constructor(
    /** How long a requested approval can be decided and used, from the execution store's time when it is requested. */
    public val expiresIn: Duration,
    /**
     * The lease the call's start records: only the process that started the call runs its handler, and only while the
     * lease is live; a handler still running when it ends is cancelled and the call's outcome is unknown. Null takes
     * the agent's run timeout plus 30 seconds, or 10 minutes and 30 seconds without one.
     */
    public val lease: Duration?,
    internal val principalOf: (Input, C) -> String,
    internal val tenantOf: (Input, C) -> String,
    internal val domainVersionOf: (Input, C) -> String,
    private val approvers: suspend (ApprovalRecord, String) -> Boolean,
    /**
     * True when an approver may approve a call with other arguments than the model's (`ApprovalDecision.approve(...,
     * arguments)`); false, the default, when only the call as requested can be approved.
     */
    public val editable: Boolean,
    internal val condition: ApprovalCondition<Input, C>?,
) {
    /** True when `onlyWhen` decides which calls of a turn need a person; false when every call does. */
    public val conditional: Boolean get() = condition != null

    /** True when that `onlyWhen` also counts the turn's earlier calls of the tool; false for one that reads the call alone. */
    internal val cumulative: Boolean get() = condition?.because != null

    /** True when the tool's approver rule accepts [decidedBy] as the one who decides [approval]. */
    public suspend fun accepts(approval: ApprovalRecord, decidedBy: String): Boolean = approvers(approval, decidedBy)

    /** What an approval of the call with [arguments] binds; [decode] reads the arguments of a call as the tool's input. */
    internal fun inputsOf(arguments: JsonObject, context: C, decode: (JsonObject) -> Input): ApprovalInputs {
        val input = decode(arguments)
        return ApprovalInputs(
            principalOf(input, context),
            tenantOf(input, context),
            domainVersionOf(input, context),
            condition?.let { rule -> { earlier -> rule.asks(input, context, earlier.map(decode)) } },
        )
    }

    /** What a person is told of a call with some arguments after the turn's earlier ones; null unless [cumulative]. */
    internal fun reasonOf(decode: (JsonObject) -> Input): ((JsonObject, List<JsonObject>) -> String)? =
        condition?.because?.let { because -> { arguments, earlier -> because(decode(arguments), earlier.map(decode)) } }

    /** Returns a copy with [expiresIn] replaced; it must be positive and finite (KAIT-E216 otherwise). */
    public fun withExpiresIn(expiresIn: Duration): ToolApproval<Input, C> =
        ToolApproval(positiveExpiry(expiresIn), lease, principalOf, tenantOf, domainVersionOf, approvers, editable, condition)

    /** Returns a copy with [lease] replaced; it must be positive and finite, or null (KAIT-E216 otherwise). */
    public fun withLease(lease: Duration?): ToolApproval<Input, C> =
        ToolApproval(expiresIn, positiveLease(lease), principalOf, tenantOf, domainVersionOf, approvers, editable, condition)

    /** Returns a copy with [editable] replaced. */
    public fun withEditable(editable: Boolean): ToolApproval<Input, C> =
        ToolApproval(expiresIn, lease, principalOf, tenantOf, domainVersionOf, approvers, editable, condition)

    override fun toString(): String =
        "ToolApproval(expiresIn=$expiresIn, lease=$lease, editable=$editable, conditional=$conditional, cumulative=$cumulative)"
}

internal fun positiveExpiry(expiresIn: Duration): Duration = expiresIn.also {
    if (!it.isPositive() || it.isInfinite()) {
        throw KaitConfigurationException(
            "KAIT-E216",
            "requireApproval got expiresIn $it, which is not a positive, finite time, so the tool was not declared. " +
                "Pass how long a person may take to decide and the decision stays valid, such as 30.minutes.",
        )
    }
}

internal fun positiveLease(lease: Duration?): Duration? = lease.also {
    if (it != null && (!it.isPositive() || it.isInfinite())) {
        throw KaitConfigurationException(
            "KAIT-E216",
            "requireApproval got lease $it, which is not a positive, finite time, so the tool was not declared. Pass " +
                "a lease longer than the tool can run, or none to take the agent's run timeout plus a margin.",
        )
    }
}

/** Experimental: result of [Tool.admit]; a denied call never runs. */
@ExperimentalKaitApi
public sealed interface ToolAdmission {
    /** The call must not run; [error] says why. */
    public class Denied internal constructor(
        /** Denial, configuration error, or argument error that stopped the call. */
        public val error: KaitException,
    ) : ToolAdmission

    /** The call passed the allow check and key derivation. */
    public class Admitted internal constructor(
        /** Tool call arguments as a JSON object. */
        public val arguments: JsonObject,
        /** Idempotency key derived by the tool's key function, or null under [WriteRepeat.NewWrite] or a read with none. */
        public val declaredIdempotencyKey: String?,
        private val tool: Tool,
        private val claims: List<LimitClaim>,
        private val run: suspend (String) -> ToolContent,
    ) : ToolAdmission {
        private val used = java.util.concurrent.atomic.AtomicBoolean(false)

        @Volatile
        private var claimed = false

        /** What the call counts toward its tool's limits, for a runtime that holds it in the call's step; without asking, the call never runs. */
        internal fun claimLimits(): List<LimitClaim> = claims.also { claimed = true }

        /**
         * Runs the handler with [idempotencyKey], once: a second call throws [KaitConfigurationException] KAIT-E134
         * and does not run it, so authority admitted once cannot run again after it was revoked. To retry, call
         * [Tool.admit] again, which runs the allow check again, and execute the new admission with the same key; the
         * agent runtime also runs its tool restrictions again before each retry. In the block of a
         * [KaitRunScope.readStep] a write admitted outside it throws KAIT-E146 and stays unused. A call of a tool with
         * [Tool.limits] throws KAIT-E248 and stays unused unless a runtime holds what it counts. It returns the text of
         * what the handler returned; [executeForContent] returns all of it.
         */
        public suspend fun execute(idempotencyKey: String): String = executeForContent(idempotencyKey).text

        /** [execute], returning all the handler returned: its text, parts, artifacts and next call. The two share one use. */
        public suspend fun executeForContent(idempotencyKey: String): ToolContent {
            require(idempotencyKey.isNotBlank()) {
                "ToolAdmission.Admitted.execute needs a non-blank idempotency key; pass " +
                    "declaredIdempotencyKey when present, otherwise a stable id for this call."
            }
            writeRefusal(tool)?.let { throw it }
            if (tool.limits.isNotEmpty() && !claimed) throw limitNeedsStep(tool.name, "this call")
            if (!used.compareAndSet(false, true)) {
                throw KaitConfigurationException(
                    "KAIT-E134",
                    "The admission of tool '${tool.name}' was already executed, so the handler was not run again. An admission runs " +
                        "once; to retry, call Tool.admit again, which checks the call again, and execute the new " +
                        "admission with the same idempotency key.",
                )
            }
            return run(idempotencyKey)
        }
    }

    /**
     * The call passed the allow check and key derivation, but its tool runs only after a person approved exactly this
     * call, and nothing public can run it: only an agent runtime, given an approval it loaded from its execution store,
     * admits it, and records the call's start there before the handler runs. A runtime requests the approval with an
     * [ApprovalBinding] of [principal], [tenant] and [domainVersion].
     */
    public class NeedsApproval internal constructor(
        private val tool: Tool,
        private val context: Any?,
        /** Tool call arguments as a JSON object. */
        public val arguments: JsonObject,
        /** Idempotency key derived by the tool's key function, or null under [WriteRepeat.NewWrite]. */
        public val declaredIdempotencyKey: String?,
        private val inputs: ApprovalInputs,
        /** What the call counts toward its tool's limits. */
        internal val claims: List<LimitClaim>,
    ) : ToolAdmission {
        /** Principal the call acts for, from the tool's approval declaration. */
        public val principal: String get() = inputs.principal

        /** Tenant the call acts in, from the tool's approval declaration. */
        public val tenant: String get() = inputs.tenant

        /** Version of the business object the call is about, from the tool's approval declaration. */
        public val domainVersion: String get() = inputs.domainVersion

        /** The tool's approval declaration: expiry, lease and approver rule. */
        public val approval: ToolApproval<*, *> get() = tool.approval!!

        /**
         * [Admitted] when [approval] permits exactly this call at [now], the execution store's time: approved, for this
         * tool, arguments (the approver's, when they changed them), principal, tenant and domain version, not expired,
         * and decided by someone the tool's approver rule accepts. Otherwise [Denied] with a [ToolDeniedException] saying which, and nothing runs. The run and tool
         * call the approval names are the runtime's to check, and so is using one approval for one operation only.
         */
        internal suspend fun admitWith(approval: ApprovalRecord, now: Instant): ToolAdmission {
            val binding = approval.approvedBinding
            val refusal = when {
                approval.state != ApprovalState.Approved -> "approval '${approval.approvalId}' is ${approval.state}, not approved"
                binding.toolName != tool.name || binding.argumentsHash != canonicalArgumentsHash(arguments) ||
                    binding.principal != principal || binding.tenant != tenant || binding.domainVersion != domainVersion ->
                    "approval '${approval.approvalId}' was given for another call (tool, arguments, principal, tenant " +
                        "or domain version)"
                !now.isBefore(approval.expiresAt) -> "approval '${approval.approvalId}' expired at ${approval.expiresAt}"
                approval.decidedBy?.let { this.approval.accepts(approval, it) } != true -> {
                    // The model reads the reason, so only the cause names the decider.
                    val reason = "approval '${approval.approvalId}' was decided by someone the tool's approver rule does not accept"
                    val decider = IllegalStateException("Approval '${approval.approvalId}' was decided by '${approval.decidedBy}'.")
                    return Denied(ToolDeniedException(tool.name, reason, restriction = null, cause = decider))
                }
                else -> null
            }
            if (refusal != null) return Denied(ToolDeniedException(tool.name, refusal))
            return admitted()
        }

        /** What the tool's `onlyWhen` says of this call after the [earlier] ones, true without one; throws what it throws. */
        internal suspend fun needsPerson(earlier: List<JsonObject>): Boolean = inputs.onlyWhen?.invoke(earlier) ?: true

        /** [Admitted] without an approval, for a call `onlyWhen` needed no person for; [Denied] when the tool declares none. */
        internal fun admitUnasked(): ToolAdmission = if (inputs.onlyWhen != null) {
            admitted()
        } else {
            Denied(ToolDeniedException(tool.name, "every call of tool '${tool.name}' needs a person's approval"))
        }

        private fun admitted(): Admitted =
            Admitted(arguments, declaredIdempotencyKey, tool, claims) { key -> tool.execute(arguments, context, key) }
    }
}

/**
 * Experimental gated tool callable for external adapters (MCP, OpenAPI,
 * AG-UI); adapters need no core internals. Calling it runs the tool's own
 * allow check and declared idempotency key through [Tool.admit], not an
 * agent's restrictTools rules, middleware, budget or timeout. A write
 * declared with [WriteRepeat.NewWrite] gets a new random key on every call, so a
 * retried external write is not deduplicated; give it a key function instead.
 * It does not expose the tool's retry policy, timeout or [ToolSpec]: [call] runs the
 * handler once, unbounded, and never retries, and the adapter publishes [name],
 * [description] and [parameters] in its own format.
 */
@ExperimentalKaitApi
public class ManagedTool<C> internal constructor(
    private val tool: Tool,
) {
    /** Tool name. */
    public val name: String get() = tool.name
    /** Tool description. */
    public val description: String get() = tool.description
    /** JSON schema object describing tool arguments. */
    public val parameters: JsonObject get() = tool.parameters
    /** True when the tool modifies external state. */
    public val writes: Boolean get() = tool.writes
    /** True when write calls may run in parallel with other parallel writes. */
    public val parallel: Boolean get() = tool.parallel

    /**
     * Runs the gate, then the handler once. The handler gets the key the tool's key function derived; a write
     * declared with [WriteRepeat.NewWrite] gets `external:<name>:<random UUID>`, new on every call, because an
     * external call has no run, step or index to derive an operation id from. Two calls never share that key, so
     * a caller's retry is a second write: give a write that may be retried a key function. It returns the text of what
     * the handler returned; [callForContent] returns all of it.
     */
    public suspend fun call(arguments: JsonObject, context: C): String = callForContent(arguments, context).text

    /** [call], returning all the handler returned: its text, parts, artifacts and next call. */
    public suspend fun callForContent(arguments: JsonObject, context: C): ToolContent =
        when (val admission = tool.admit(arguments, context)) {
            is ToolAdmission.Denied -> throw admission.error
            is ToolAdmission.NeedsApproval -> throw approvalNeeded(tool.name, "a ManagedTool call")
            is ToolAdmission.Admitted -> {
                if (tool.limits.isNotEmpty()) throw limitNeedsStep(tool.name, "a ManagedTool call")
                currentCoroutineContext().ensureActive()
                admission.executeForContent(
                    admission.declaredIdempotencyKey ?: "external:${tool.name}:${java.util.UUID.randomUUID()}",
                )
            }
        }
}

/** One gated tool call as seen by wrapToolCall and restrictions; changed copies come from the `with` functions. */
public class ToolCallRequest private constructor(
    /** The model-requested tool call. */
    public val call: ToolCall,
    /** The registered tool being called. */
    public val tool: Tool,
    /** Id of the run making this call, a child scope's own id inside one; empty outside a run. */
    public val runId: String,
    /** Idempotency key derived by the tool's key function, or null under [WriteRepeat.NewWrite] or a read with none. */
    public val declaredIdempotencyKey: String?,
    /**
     * Kait-assigned operation identity `runId:step:index`, stable on replay; `runId:<step id>@<version>:step:index`
     * for a run scope tool call inside a durable step; inside a child scope its run id is the root scope's, not
     * [runId]. '%', ':' and '@' in a run or step id are written `%25`, `%3A` and `%40`, so two operations never
     * share one. Empty outside a run.
     */
    public val operationId: String,
) {
    /** Request outside a run: empty [runId] and [operationId] and no declared key; set them with the `with` functions. */
    public constructor(call: ToolCall, tool: Tool) : this(
        call, tool, runId = "", declaredIdempotencyKey = null, operationId = "",
    )

    /** Name of the tool the model called, from [call]. */
    public val name: String get() = call.name
    /** Tool call arguments as a JSON object. */
    public val arguments: JsonObject get() = call.arguments
    /**
     * Declared key when present, else the Kait-assigned [operationId]. A request with a blank [operationId], such as
     * one built outside a run, falls back to `runId:callId`, which is `:callId` when [runId] is empty too; as in an
     * operation id, '%', ':' and '@' in either part are written `%25`, `%3A` and `%40`.
     */
    public val idempotencyKey: String
        get() = declaredIdempotencyKey
            ?: operationId.ifBlank { "${operationIdPart(runId)}:${operationIdPart(call.id)}" }

    /** Returns a copy with [call] replaced. */
    public fun withCall(call: ToolCall): ToolCallRequest =
        ToolCallRequest(call, tool, runId, declaredIdempotencyKey, operationId)

    /** Returns a copy with [tool] replaced. */
    public fun withTool(tool: Tool): ToolCallRequest =
        ToolCallRequest(call, tool, runId, declaredIdempotencyKey, operationId)

    /** Returns a copy with [runId] replaced. */
    public fun withRunId(runId: String): ToolCallRequest =
        ToolCallRequest(call, tool, runId, declaredIdempotencyKey, operationId)

    /** Returns a copy with [declaredIdempotencyKey] replaced. */
    public fun withDeclaredIdempotencyKey(declaredIdempotencyKey: String?): ToolCallRequest =
        ToolCallRequest(call, tool, runId, declaredIdempotencyKey, operationId)

    /** Returns a copy with [operationId] replaced. */
    public fun withOperationId(operationId: String): ToolCallRequest =
        ToolCallRequest(call, tool, runId, declaredIdempotencyKey, operationId)

    override fun equals(other: Any?): Boolean =
        other is ToolCallRequest &&
            call == other.call &&
            tool == other.tool &&
            runId == other.runId &&
            declaredIdempotencyKey == other.declaredIdempotencyKey &&
            operationId == other.operationId

    override fun hashCode(): Int = listOf(call, tool, runId, declaredIdempotencyKey, operationId).hashCode()

    override fun toString(): String =
        "ToolCallRequest(call=$call, tool=$tool, runId=$runId, declaredIdempotencyKey=$declaredIdempotencyKey, " +
            "operationId=$operationId)"
}

/** [text] as one part of an operation id: '%', ':' and '@' percent-encoded, the encoding kait-core's operation ids use. */
internal fun operationIdPart(text: String): String =
    if (text.none { it == '%' || it == ':' || it == '@' }) {
        text
    } else {
        text.replace("%", "%25").replace(":", "%3A").replace("@", "%40")
    }

/** DSL marker preventing implicit receiver leakage in Kait builders. */
@DslMarker
public annotation class KaitDsl

/**
 * Builder registering read and write tools; every tool name must match `^[a-zA-Z0-9_-]{1,64}$`, a Kait rule chosen to
 * stay portable across providers, or registration throws [KaitConfigurationException] (KAIT-E213). Its constructor is
 * public, unlike the other builders, so a tool list can be built outside an agent:
 * `ToolsBuilder<C>().apply { readTool<...>(...) }.build()`.
 */
@KaitDsl
public class ToolsBuilder<C> public constructor() {
    internal val tools: MutableList<Tool> = mutableListOf()

    /** Returns the registered tools as an immutable list. */
    public fun build(): List<Tool> = tools.toList()

    /** Experimental: registered tools as gated callables for adapters. */
    @ExperimentalKaitApi
    public fun buildManaged(): List<ManagedTool<C>> =
        tools.map { ManagedTool(it) }

    /**
     * Gives the model a tool that reads: when the model calls [name], Kait decodes the arguments into [Input], whose
     * schema the model sees with [description], and sends the handler's text back. The handler receives the input and
     * the run context. [allow] (default none) gates each call like a write's, and [retry] sets the retry policy
     * (default [ToolRetryPolicy.Never]). [timeout] bounds each run of this tool's handler in place of the agent's
     * `toolCallTimeout`, which null leaves in force: 1 millisecond to 24 hours (else KAIT-E216), and a run that goes
     * over fails with [ToolTimeoutException] (KAIT-E113).
     *
     * If the handler throws, the model reads that the call failed and may call again: a [ToolException]'s own
     * message, or else a fixed text with the tool's name and KAIT-E104 (`toolErrorText` changes it); one WARN line is
     * logged (`onToolError` replaces it), and with `throwOnToolError = true` the run fails instead. Arguments that do
     * not decode never reach the handler, but scalars decode leniently: a number sent for a string field arrives as its
     * text, and a numeric string for a number field is parsed. Cancellation propagates. Declare a tool that changes
     * anything with [writeTool]: Kait does not notice a write declared here, gives it no key and no unknown outcome, and
     * does not refuse it in a [KaitRunScope.readStep].
     *
     * Kait does not switch dispatcher: the handler runs in the coroutine context of the `invoke` call, or of the
     * coroutine collecting `stream`, under the run's timeout. Consecutive reads of one model step run concurrently, up
     * to `maxParallelTools` (default 8), so wrap blocking calls in `withContext(Dispatchers.IO)`.
     */
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        noinline allow: (suspend (Input, C) -> ToolDecision)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), allow, retry, timeout, handler)
    }

    /**
     * Gives the model a tool that reads, with a handler that receives only the input, no allow check and no retry.
     * Failures and dispatch are as for the `readTool` that takes `allow`.
     */
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        noinline handler: suspend (Input) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), null, ToolRetryPolicy.Never, null) {
            input, _ -> handler(input)
        }
    }

    /**
     * Registers a read-only tool with schema derived from [Input], a [retry] policy and a [timeout] for each run of its
     * handler; the handler receives only the input.
     */
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> readTool(
        name: String,
        description: String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        timeout: Duration? = null,
        noinline handler: suspend (Input) -> String,
    ) {
        registerReadTool(name, description, serializer<Input>(), null, retry, timeout) {
            input, _ -> handler(input)
        }
    }

    /**
     * Experimental: [readTool] whose handler returns a value Kait encodes for the model: a `String` is sent as it is,
     * a [ToolContent] gives the model its text and parts and the application its artifacts, and any other [Output] is
     * sent as its JSON, so it must be `@Serializable`. Name both types, `readTool<In, Out>(...)`; with only the input
     * named the handler returns `String`.
     */
    @ExperimentalKaitApi
    @JvmName("readToolValue")
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input, reified Output> readTool(
        name: String,
        description: String,
        noinline allow: (suspend (Input, C) -> ToolDecision)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C) -> Output,
    ) {
        val output = toolOutputSerializer<Output>()
        registerContentReadTool(name, description, serializer<Input>(), allow, retry, timeout) { input, context ->
            toolContentOf(output, handler(input, context))
        }
    }

    /** Experimental: [readTool] whose handler takes only the input and returns a value Kait encodes, as above. */
    @ExperimentalKaitApi
    @JvmName("readToolValue")
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input, reified Output> readTool(
        name: String,
        description: String,
        noinline handler: suspend (Input) -> Output,
    ) {
        val output = toolOutputSerializer<Output>()
        registerContentReadTool(name, description, serializer<Input>(), null, ToolRetryPolicy.Never, null) { input, _ ->
            toolContentOf(output, handler(input))
        }
    }

    /**
     * Experimental: [readTool] with a [retry] policy and a [timeout] whose handler takes only the input and returns a
     * value Kait encodes.
     */
    @ExperimentalKaitApi
    @JvmName("readToolValue")
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input, reified Output> readTool(
        name: String,
        description: String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        timeout: Duration? = null,
        noinline handler: suspend (Input) -> Output,
    ) {
        val output = toolOutputSerializer<Output>()
        registerContentReadTool(name, description, serializer<Input>(), null, retry, timeout) { input, _ ->
            toolContentOf(output, handler(input))
        }
    }

    /**
     * Experimental: registers a read-only tool that takes no arguments, written `readTool(name, description) { -> text }`;
     * its schema is an object with no properties, and a call with arguments fails like any argument error.
     */
    @ExperimentalKaitApi
    public fun readTool(
        name: String,
        description: String,
        handler: suspend () -> String,
    ) {
        registerReadTool(name, description, NoToolArguments.serializer(), null, ToolRetryPolicy.Never, null) { _, _ -> handler() }
    }

    /** Experimental: the [readTool] that takes no arguments, with a [timeout] for each run of its handler. */
    @ExperimentalKaitApi
    public fun readTool(
        name: String,
        description: String,
        timeout: Duration?,
        handler: suspend () -> String,
    ) {
        registerReadTool(name, description, NoToolArguments.serializer(), null, ToolRetryPolicy.Never, timeout) { _, _ -> handler() }
    }

    /**
     * Gives the model a tool that changes something, such as placing an order. A call whose outcome is unknown (KAIT-E123)
     * may have taken effect: ask the other system before you repeat it.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [allow] is required and runs before every call: a [ToolDecision.Deny], or an exception it throws, stops the call
     * and the handler never runs. [idempotencyKey] is required: a function deriving a stable key from the input and
     * context, or, with the overload that takes `repeat`, [WriteRepeat.NewWrite]. Never put a request, message or run
     * id in the key: the same write asked again in a new request then runs twice. The handler always receives the
     * input, the run context, and the call's idempotency key, to pass on to the system it writes to: the derived key,
     * the same on every [ToolRetryPolicy.Transient] attempt. There is no handler shape without the key; write `{ input,
     * context, _ -> }` only where the other system cannot take one. Defaults: [retry] [ToolRetryPolicy.Never], and
     * [parallel] false, so each write runs alone. [timeout] bounds each run of this tool's handler in place of the
     * agent's `toolCallTimeout`, which null leaves in force: 1 millisecond to 24 hours (else KAIT-E216). A run that
     * goes over may have landed, so it is repeated only under [ToolRetryPolicy.Transient], with the same key, and
     * otherwise ends unknown (KAIT-E123).
     *
     * [allow] may suspend, for example to ask a person, within the run's timeout. The tool's own check runs first, then
     * each `restrictTools` rule, all before any `wrapToolCall` middleware. The model reads a denial as
     * `Error: tool call denied: <reason>`; with `throwOnToolError = true` it throws [ToolDeniedException] (KAIT-E114).
     * A key function that throws, or returns a blank key (KAIT-E118), also stops the call.
     *
     * If the handler throws [ToolException], the write did not happen and the model reads its message; any other
     * exception leaves the outcome unknown (KAIT-E123), since the write may have taken effect. Kait does not switch
     * dispatcher: [allow], [idempotencyKey] and the handler run in the coroutine context of the `invoke` call, or of
     * the coroutine collecting `stream`, under the run's timeout; wrap blocking calls in `withContext(Dispatchers.IO)`.
     */
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: (Input, C) -> String,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, retry, parallel, timeout, handler,
        )
    }

    /**
     * Registers a write tool with no idempotency key derived from the call: [repeat] is [WriteRepeat.NewWrite], so a
     * repeated call is a new write, also after a call whose outcome is unknown (KAIT-E123).
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     * One case is refused: a turn of `start` whose model calls the tool again with the same arguments, while the outcome of
     * the first call is unknown. Another run does not know that it is the same write.
     * Otherwise as the [writeTool] with an `idempotencyKey`; the handler receives the call's operation id as its key, and
     * a [ToolRetryPolicy.Transient] [retry] throws [KaitConfigurationException] (KAIT-E209), since a retry could repeat
     * the write.
     */
    @OptIn(ExperimentalSerializationApi::class)
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        repeat: WriteRepeat,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerRepeatWriteTool(name, description, serializer<Input>(), allow, repeat, retry, parallel, timeout, handler)
    }

    /**
     * Experimental: registers a write tool that runs only after a person approved exactly the call, as [approval]
     * declares (see [requireApproval]). A call whose outcome is unknown (KAIT-E123) may have taken effect.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * Otherwise as the [writeTool] without an approval. An agent with such a tool needs an execution store
     * (`executionStore` in `createAgent { }`), and only `start`, `resume` and `streamTurn` run it: `invoke` and
     * `stream` fail with KAIT-E135 before any tool of the step runs, and so does a run scope's tool port, where
     * `callAfterApproval` calls it. [allow] runs before the approval is requested and again before the call runs. A
     * null [approval] asks no one: the tool is then the [writeTool] without one, so a function that registers tools can
     * hand on the approval, or the null, that its caller gave it.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: (Input, C) -> String,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerApprovalWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, approval, retry, parallel, timeout, handler,
        )
    }

    /**
     * Experimental: the [writeTool] with an approval, for a write with no idempotency key derived from the call. A call
     * whose outcome is unknown (KAIT-E123) may have taken effect.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     * [repeat] is [WriteRepeat.NewWrite], as in the [writeTool] that takes `repeat`. A null [approval] asks no one.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        repeat: WriteRepeat,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerApprovalRepeatWriteTool(
            name, description, serializer<Input>(), allow, repeat, approval, retry, parallel, timeout, handler,
        )
    }

    /**
     * Experimental: the [writeTool] whose calls count toward [limits] over every run, each from [limitTotal]. A call whose
     * outcome is unknown (KAIT-E123) may have taken effect and keeps its amount held.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * A call that would go over a limit is refused and the handler never runs. With an [approval], a person is asked for a
     * call that would go over, whatever its `onlyWhen` says, and may let it through. An agent with such a tool needs an
     * execution store, and only `start`, `resume` and `streamTurn` run it, and `callAfterApproval` in a run scope:
     * anywhere else it fails with KAIT-E248 before the handler.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: (Input, C) -> String,
        approval: ToolApproval<Input, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        limits: List<ToolLimit<Input, C>>,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerContentWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, approval, retry, parallel, timeout, limits,
        ) { input, context, key -> ToolContent(handler(input, context, key)) }
    }

    /**
     * Experimental: the [writeTool] with [limits] for a write that takes [repeat] in place of an idempotency key function. A
     * call whose outcome is unknown (KAIT-E123) may have taken effect.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    public inline fun <reified Input> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<Input, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        limits: List<ToolLimit<Input, C>>,
        noinline handler: suspend (Input, C, String) -> String,
    ) {
        registerContentWriteTool(
            name, description, serializer<Input>(), allow, null, approval, retry, parallel, timeout, limits,
        ) { input, context, key -> ToolContent(handler(input, context, key)) }
    }

    /**
     * Experimental: a limit on what a tool's calls come to over every run, in every process on one execution store, for
     * `writeTool(..., limits = ...)`.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * At most 100.00 refunded for a customer in a day:
     *
     * ```
     * limits = listOf(
     *     limitTotal(max = 100_00, key = { _, user -> "refund-cents/${user.id}/${LocalDate.now()}" }, amount = { refund, _ -> refund.cents }),
     * )
     * ```
     *
     * [key] names the total a call counts toward: what is counted, for whom and in which period, each part of it in the
     * text. It is used as it is, so tools that return the same key share one total, and one that leaves out the customer
     * or the tenant counts all of them together. Nothing resets a total: a new period is a new key. [amount] is what the
     * call counts, a whole number from 0 to 2^53 in a unit you choose, such as cents; [max], in the same unit, is the most
     * the total may come to. Both functions run after `allow` let the call through and must not suspend.
     *
     * The amount is held when the call starts, in the same store transaction, so of two calls that together go over the
     * limit one is refused, in one reply or in two processes. A call that completed keeps its amount in the total; one
     * that failed or was refused gives it back; one whose outcome is unknown holds it until the write is reconciled. An
     * approver's changed arguments are counted, not the model's.
     *
     * When a call is refused for this limit, the model reads that it did not run, its amount and [max], and that it must
     * not split the amount. An approver reads the amount, [max] and what earlier calls took. [because] stands after either
     * text, as "The limit says: ...", and replaces neither. Write the rule and what to do instead, not what one customer
     * had: it is read for every call over the limit. No text holds the key. So Kait's own text names no period, and without
     * [because] a model may tell the user one of its own: name the period there.
     *
     * A [max] out of range is KAIT-E216; a key that is blank, over 512 characters or the same for two limits of one call
     * refuses the call (KAIT-E250).
     */
    @ExperimentalKaitApi
    public fun <Input> limitTotal(
        max: Long,
        key: (input: Input, context: C) -> String,
        amount: (input: Input, context: C) -> Long,
        because: String? = null,
    ): ToolLimit<Input, C> = ToolLimit(requireLimitMax(max), because?.takeUnless { it.isBlank() }, key, amount)

    /**
     * Experimental: [writeTool] whose handler returns a value: a `String` or a [ToolContent] as it is, any other [Output]
     * as its JSON. A call whose outcome is unknown (KAIT-E123) may have taken effect.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * [Output] must be `@Serializable`. Name both types, `writeTool<In, Out>(...)`. [approval] and [limits] are
     * those of the [writeTool]s that take them; null asks no one and an empty list counts nothing.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    @JvmName("writeToolValue")
    public inline fun <reified Input, reified Output> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        noinline idempotencyKey: (Input, C) -> String,
        approval: ToolApproval<Input, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        limits: List<ToolLimit<Input, C>> = emptyList(),
        noinline handler: suspend (Input, C, String) -> Output,
    ) {
        val output = toolOutputSerializer<Output>()
        registerContentWriteTool(
            name, description, serializer<Input>(), allow, idempotencyKey, approval, retry, parallel, timeout, limits,
        ) { input, context, key -> toolContentOf(output, handler(input, context, key)) }
    }

    /**
     * Experimental: the [writeTool] above for a write that takes [repeat] in place of an idempotency key function. A call
     * whose outcome is unknown (KAIT-E123) may have taken effect.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @ExperimentalKaitApi
    @JvmName("writeToolValue")
    public inline fun <reified Input, reified Output> writeTool(
        name: String,
        description: String,
        noinline allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<Input, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        timeout: Duration? = null,
        limits: List<ToolLimit<Input, C>> = emptyList(),
        noinline handler: suspend (Input, C, String) -> Output,
    ) {
        val output = toolOutputSerializer<Output>()
        registerContentWriteTool(
            name, description, serializer<Input>(), allow, null, approval, retry, parallel, timeout, limits,
        ) { input, context, key -> toolContentOf(output, handler(input, context, key)) }
    }

    /**
     * Experimental: declares how a write tool's calls are approved, for `writeTool(..., approval = ...)`.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * Each call is bound to the [principal] it acts for, the [tenant] it acts in and the [domainVersion] of the business
     * object it is about (a quote, an order revision), all derived from the call's input and the run context, besides its run,
     * tool call, tool and arguments: an approval of any other binding is never used. [approvers] decides who may
     * decide: it gets the pending approval, its binding included, and the decider's principal, and is asked when a
     * decision is recorded through `resume` and again where the tool's handler is called. A requested approval can be
     * decided and used for [expiresIn] from the execution store's time at the request. [lease] bounds how long the
     * process that started the call may run it (null: the agent's run timeout plus 30 seconds): the handler is
     * cancelled when it ends and the call's outcome is unknown. Only the call as requested can be approved; the
     * overload with `editable` lets an approver change its arguments. An [expiresIn] or
     * [lease] that is not positive, or is infinite, throws KaitConfigurationException (KAIT-E216).
     */
    @ExperimentalKaitApi
    public fun <Input> requireApproval(
        principal: (Input, C) -> String,
        tenant: (Input, C) -> String,
        domainVersion: (Input, C) -> String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
        expiresIn: Duration,
        lease: Duration? = null,
    ): ToolApproval<Input, C> =
        requireApproval(principal, tenant, domainVersion, approvers, expiresIn, lease, editable = false)

    /**
     * Experimental: [requireApproval] where, with [editable], an approver may approve a call with other arguments than
     * the model's.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * The arguments must decode as the tool's input, or the decision is refused with KAIT-E140 and nothing is
     * recorded, and they must keep the call's principal, tenant and domain version, or the call is refused where it
     * runs. The call then runs with them, gated again, under an approval of exactly them, and the model reads with
     * its result that the approver changed them.
     */
    @ExperimentalKaitApi
    public fun <Input> requireApproval(
        principal: (Input, C) -> String,
        tenant: (Input, C) -> String,
        domainVersion: (Input, C) -> String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
        expiresIn: Duration,
        lease: Duration? = null,
        editable: Boolean,
    ): ToolApproval<Input, C> =
        ToolApproval(positiveExpiry(expiresIn), positiveLease(lease), principal, tenant, domainVersion, approvers, editable, null)

    /**
     * Experimental: [requireApproval] that asks a person only for the calls [onlyWhen] is true for, such as a refund over
     * a limit.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * A turn asks the condition once per call, after the tool's `allow` let the call through and before the turn pauses,
     * and keeps the answer with the step: a resume, in this process or another, never asks it again for that call. A
     * call it is false for runs without an approval, as any other write of the turn.
     *
     * [onlyWhen] may suspend, to read a limit from a service. One that throws, or is cut off by a time limit of its own,
     * needs a person; one that a cancellation of the run or its timeout stops leaves the turn as it was, with nothing of
     * the reply run. It has no time limit but the run's.
     *
     * The condition sees one call. Two refunds of 60 both pass a limit of 100: the overload with `because` counts them
     * together. Everywhere else the condition is not read and every call needs a person: `invoke` and `stream` refuse the
     * tool (KAIT-E135), and `callAfterApproval` always asks.
     */
    @ExperimentalKaitApi
    public fun <Input> requireApproval(
        principal: (Input, C) -> String,
        tenant: (Input, C) -> String,
        domainVersion: (Input, C) -> String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
        expiresIn: Duration,
        lease: Duration? = null,
        editable: Boolean = false,
        onlyWhen: suspend (Input, C) -> Boolean,
    ): ToolApproval<Input, C> = ToolApproval(
        positiveExpiry(expiresIn), positiveLease(lease), principal, tenant, domainVersion, approvers, editable,
        ApprovalCondition({ input, context, _ -> onlyWhen(input, context) }, because = null),
    )

    /**
     * Experimental: [requireApproval] for a limit on a whole turn, such as refunds of more than 100 in total: [onlyWhen]
     * and [because] also get `earlier`, the inputs of the turn's earlier calls of this tool, oldest first.
     * `verifyWrites` in kait-test searches this write under stops, lost replies and repeats.
     *
     * ```
     * requireApproval(
     *     ...,
     *     because = { refund, earlier -> "Refunds of ${earlier.sumOf { it.amount } + refund.amount} in this turn; over 100 needs a person." },
     *     onlyWhen = { refund, _, earlier -> earlier.sumOf { it.amount } + refund.amount > 100 },
     * )
     * ```
     *
     * A call reserves its place when the model asks for it. The calls of one reply are decided in their order, each with
     * the ones before it in `earlier` though none has run, so of two refunds of 60 in one reply the second needs a person.
     * `earlier` holds a call with the arguments it runs with, an approver's changes included. It keeps a call that is
     * running, or whose outcome is unknown, until that write is reconciled, and leaves out one that was refused, denied,
     * expired or recorded as failed. When a resume finds that an approver raised an earlier call, the rule is asked again
     * before anything of the step is written, and can only add a person, never remove one.
     *
     * The amounts are the model's: let the tool's `allow` refuse one that is negative or out of range, or it makes room for
     * the others or overflows the sum.
     *
     * [because] is what the person who decides reads as [PendingApproval.because]. It is asked each time the approval is
     * shown, so it names the total of that moment; it gets no context, since those who decide have none. One that throws or
     * is blank is replaced by a sentence that says so.
     *
     * When a middleware shortened the history so far that the arguments of an earlier call are gone, the total is not
     * known, and the call needs a person. The rule counts this tool in this turn only: not another tool, not a child
     * agent's run, not another turn of the conversation, and not a turn that runs at the same time. For a total over
     * those, give the tool a [limitTotal] too. The rest is as for the condition on one call.
     */
    @ExperimentalKaitApi
    public fun <Input> requireApproval(
        principal: (Input, C) -> String,
        tenant: (Input, C) -> String,
        domainVersion: (Input, C) -> String,
        approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean,
        expiresIn: Duration,
        lease: Duration? = null,
        editable: Boolean = false,
        because: (input: Input, earlier: List<Input>) -> String,
        onlyWhen: suspend (input: Input, context: C, earlier: List<Input>) -> Boolean,
    ): ToolApproval<Input, C> = ToolApproval(
        positiveExpiry(expiresIn), positiveLease(lease), principal, tenant, domainVersion, approvers, editable,
        ApprovalCondition(onlyWhen, because),
    )

    /** Not for direct use: code compiled before [readTool] took a `timeout` calls it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerReadTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: (suspend (Input, C) -> ToolDecision)?,
        retry: ToolRetryPolicy,
        handler: suspend (Input, C) -> String,
    ) {
        registerReadTool(name, description, serializer, allow, retry, null, handler)
    }

    /** Not for direct use: the public inline [readTool] overloads call it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerReadTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: (suspend (Input, C) -> ToolDecision)?,
        retry: ToolRetryPolicy,
        timeout: Duration?,
        handler: suspend (Input, C) -> String,
    ) {
        registerContentReadTool(name, description, serializer, allow, retry, timeout) { input, context -> ToolContent(handler(input, context)) }
    }

    /** Not for direct use: the value-returning inline [readTool] overloads call it, so it stays in the binary interface. */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerContentReadTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: (suspend (Input, C) -> ToolDecision)?,
        retry: ToolRetryPolicy,
        timeout: Duration?,
        handler: suspend (Input, C) -> ToolContent,
    ) {
        checkToolName(name)
        requireUniqueName(name)
        checkToolTimeout(name, timeout)
        val schema = JsonSchema.objectRoot(serializer.descriptor, "Tool '$name' input")
        tools += Tool(
            name, description, schema,
            hasAllow = allow != null,
            retry = retry,
            declaredTimeout = timeout,
            guard = allow?.let { check ->
                { arguments, context ->
                    val input = decodeToolInput(name, serializer, arguments)
                    @Suppress("UNCHECKED_CAST")
                    try {
                        when (val decision = check(input, context as C)) {
                            ToolDecision.Allow -> null
                            is ToolDecision.Deny -> ToolDeniedException(name, decision.reason)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        allowCheckFailed(name, e, "tools fail closed")
                    }
                }
            },
        ) { arguments, context, _ ->
            @Suppress("UNCHECKED_CAST")
            handler(decodeToolInput(name, serializer, arguments), context as C)
        }
    }

    /** Not for direct use: code compiled before [writeTool] took a `timeout` calls it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: (Input, C) -> String,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, idempotencyKey, null, retry, parallel, null, handler)
    }

    /** Not for direct use: the public inline [writeTool] overloads call it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: (Input, C) -> String,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, idempotencyKey, null, retry, parallel, timeout, handler)
    }

    /** Not for direct use: code compiled before [writeTool] took a `timeout` calls it, so it stays in the binary interface. */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerApprovalWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: (Input, C) -> String,
        approval: ToolApproval<Input, C>,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, idempotencyKey, approval, retry, parallel, null, handler)
    }

    /** Not for direct use: the public inline [writeTool] overload with an approval calls it, so it stays in the binary interface. */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerApprovalWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: (Input, C) -> String,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, idempotencyKey, approval, retry, parallel, timeout, handler)
    }

    /** Not for direct use: code compiled before [writeTool] took a `timeout` calls it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerRepeatWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, null, null, retry, parallel, null, handler)
    }

    /** Not for direct use: the public inline [writeTool] overload that takes `repeat` calls it, so it stays in the binary interface. */
    @PublishedApi
    internal fun <Input> registerRepeatWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, null, null, retry, parallel, timeout, handler)
    }

    /** Not for direct use: code compiled before [writeTool] took a `timeout` calls it, so it stays in the binary interface. */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerApprovalRepeatWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<Input, C>,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, null, approval, retry, parallel, null, handler)
    }

    /** Not for direct use: the public inline [writeTool] overload with `repeat` and an approval calls it, so it stays in the binary interface. */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerApprovalRepeatWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerWrite(name, description, serializer, allow, null, approval, retry, parallel, timeout, handler)
    }

    private fun <Input> registerWrite(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: ((Input, C) -> String)?,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        handler: suspend (Input, C, String) -> String,
    ) {
        registerContentWriteTool(
            name, description, serializer, allow, idempotencyKey, approval, retry, parallel, timeout, emptyList(),
        ) { input, context, key ->
            ToolContent(handler(input, context, key))
        }
    }

    /**
     * Not for direct use: the inline [writeTool] overloads that return a value or take `limits` call it, so it stays in the
     * binary interface.
     */
    @PublishedApi
    @ExperimentalKaitApi
    internal fun <Input> registerContentWriteTool(
        name: String,
        description: String,
        serializer: KSerializer<Input>,
        allow: suspend (Input, C) -> ToolDecision,
        idempotencyKey: ((Input, C) -> String)?,
        approval: ToolApproval<Input, C>?,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        timeout: Duration?,
        limits: List<ToolLimit<Input, C>>,
        handler: suspend (Input, C, String) -> ToolContent,
    ) {
        checkToolName(name)
        requireUniqueName(name)
        checkToolTimeout(name, timeout)
        val keyOf = idempotencyKey
        if (retry is ToolRetryPolicy.Transient && keyOf == null) throw retryRepeatsWrite(name, "input")
        val schema = JsonSchema.objectRoot(serializer.descriptor, "Tool '$name' input")
        register(
            Tool(
                name = name,
                description = description,
                parameters = schema,
                writes = true,
                hasAllow = true,
                hasIdempotencyKey = keyOf != null,
                retry = retry,
                parallel = parallel,
                declaredTimeout = timeout,
                guard = { arguments, context ->
                    val input = decodeToolInput(name, serializer, arguments)
                    @Suppress("UNCHECKED_CAST")
                    try {
                        when (val decision = allow(input, context as C)) {
                            ToolDecision.Allow -> null
                            is ToolDecision.Deny -> ToolDeniedException(name, decision.reason)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        allowCheckFailed(name, e, "write tools fail closed")
                    }
                },
                idempotencyKeyOf = keyOf?.let { derive ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        derive(decodeToolInput(name, serializer, arguments), context as C)
                    }
                },
                approvalInputs = approval?.let { declared ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        declared.inputsOf(arguments, context as C) { decodeToolInput(name, serializer, it) }
                    }
                },
                approvalReason = approval?.reasonOf { decodeToolInput(name, serializer, it) },
                declaredApproval = approval,
                decodes = { arguments -> decodeToolInput(name, serializer, arguments) },
                declaredLimits = limits.toList(),
                claims = limits.toList().takeIf { it.isNotEmpty() }?.let { declared ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        claimsOf(name, declared, decodeToolInput(name, serializer, arguments), context as C)
                    }
                },
            ) { arguments, context, key ->
                @Suppress("UNCHECKED_CAST")
                handler(decodeToolInput(name, serializer, arguments), context as C, key)
            },
        )
    }

    /**
     * Experimental: registers an external tool from a JSON [parameters] schema.
     * Calls are not checked against [parameters], which only the model reads: the handler gets the arguments as sent.
     * External metadata is not authorization: [writes] defaults to true and a
     * write requires [allow] and an [idempotencyKey] function, or the overload
     * that takes `repeat`, else KAIT-E211; declare `writes = false` only from
     * trusted code.
     */
    @ExperimentalKaitApi
    public fun externalTool(
        name: String,
        description: String,
        parameters: JsonObject,
        writes: Boolean = true,
        allow: (suspend (JsonObject, C) -> ToolDecision)? = null,
        idempotencyKey: ((JsonObject, C) -> String)? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> String,
    ): Unit = externalTool(name, description, parameters, writes, allow, idempotencyKey, approval = null, retry, parallel, handler)

    /**
     * Experimental: the [externalTool] above whose calls a person approves first, as `writeTool(..., approval = ...)`
     * does: [approval] comes from [requireApproval] with the call's arguments as a [JsonObject] in place of a decoded
     * input, and null asks no one. A turn of `start`, `resume` or `streamTurn` pauses for it. A tool with
     * `writes = false` takes none (KAIT-E211). Arguments an approver changed are not checked against [parameters].
     */
    @ExperimentalKaitApi
    public fun externalTool(
        name: String,
        description: String,
        parameters: JsonObject,
        writes: Boolean = true,
        allow: (suspend (JsonObject, C) -> ToolDecision)? = null,
        idempotencyKey: ((JsonObject, C) -> String)? = null,
        approval: ToolApproval<JsonObject, C>?,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> String,
    ): Unit = externalContentTool(name, description, parameters, writes, allow, idempotencyKey, approval, retry, parallel) { arguments, context, key ->
        ToolContent(handler(arguments, context, key))
    }

    /**
     * Experimental: the [externalTool] with an `idempotencyKey` whose handler returns a [ToolContent], so a tool taken
     * from another system can hand back the call that reads on ([ToolContent.next]) and not only a text.
     */
    @ExperimentalKaitApi
    public fun externalContentTool(
        name: String,
        description: String,
        parameters: JsonObject,
        writes: Boolean = true,
        allow: (suspend (JsonObject, C) -> ToolDecision)? = null,
        idempotencyKey: ((JsonObject, C) -> String)? = null,
        approval: ToolApproval<JsonObject, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> ToolContent,
    ) {
        checkToolName(name)
        requireUniqueName(name)
        requireObjectSchema(name, parameters)
        if (!writes && approval != null) {
            throw KaitConfigurationException(
                "KAIT-E211",
                "External tool '$name' is declared a read and has an approval, which a read never asks for. Declare it " +
                    "a write (writes = true, or leave it out of readOnly in mcpTools), or pass no approval for it.",
            )
        }
        if (writes && allow == null) {
            throw KaitConfigurationException(
                "KAIT-E211",
                "External tool '$name' is side-effecting by default and needs " +
                    "an allow check. Pass allow = { arguments, context -> ... }, " +
                    "or declare writes = false only when trusted code knows it " +
                    "has no side effects.",
            )
        }
        if (writes && idempotencyKey == null) {
            throw KaitConfigurationException(
                "KAIT-E211",
                "External write tool '$name' needs an idempotency key choice. Pass " +
                    "idempotencyKey = { arguments, context -> ... } returning a stable key derived " +
                    "from the call, or repeat = WriteRepeat.NewWrite to accept that a repeated " +
                    "call is a new write.",
            )
        }
        registerExternal(name, description, parameters, writes, allow, idempotencyKey, approval, retry, parallel, handler)
    }

    /**
     * Experimental: registers an external write tool from a JSON [parameters] schema with no idempotency key derived
     * from the call: [repeat] is [WriteRepeat.NewWrite], so a repeated call reaches the other system as a new write.
     * Otherwise as the [externalTool] with an `idempotencyKey`; a [ToolRetryPolicy.Transient] [retry] throws
     * KAIT-E209.
     */
    @ExperimentalKaitApi
    public fun externalTool(
        name: String,
        description: String,
        parameters: JsonObject,
        allow: suspend (JsonObject, C) -> ToolDecision,
        repeat: WriteRepeat,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> String,
    ): Unit = externalTool(name, description, parameters, allow, repeat, approval = null, retry, parallel, handler)

    /** Experimental: the [externalTool] with [repeat] whose calls a person approves first; null [approval] asks no one. */
    @ExperimentalKaitApi
    public fun externalTool(
        name: String,
        description: String,
        parameters: JsonObject,
        allow: suspend (JsonObject, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<JsonObject, C>?,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> String,
    ): Unit = externalContentTool(name, description, parameters, allow, repeat, approval, retry, parallel) { arguments, context, key ->
        ToolContent(handler(arguments, context, key))
    }

    /** Experimental: the [externalTool] with [repeat] whose handler returns a [ToolContent]; null [approval] asks no one. */
    @ExperimentalKaitApi
    public fun externalContentTool(
        name: String,
        description: String,
        parameters: JsonObject,
        allow: suspend (JsonObject, C) -> ToolDecision,
        @Suppress("UNUSED_PARAMETER") repeat: WriteRepeat,
        approval: ToolApproval<JsonObject, C>? = null,
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        parallel: Boolean = false,
        handler: suspend (JsonObject, C, String) -> ToolContent,
    ) {
        checkToolName(name)
        requireUniqueName(name)
        requireObjectSchema(name, parameters)
        registerExternal(name, description, parameters, true, allow, null, approval, retry, parallel, handler)
    }

    private fun requireObjectSchema(name: String, parameters: JsonObject) {
        val schemaType = (parameters["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content
        require(schemaType == "object") {
            "External tool '$name' parameters must be a JSON schema object with " +
                "\"type\": \"object\"; pass the operation input schema, not a " +
                "scalar schema."
        }
    }

    private fun registerExternal(
        name: String,
        description: String,
        parameters: JsonObject,
        writes: Boolean,
        allow: (suspend (JsonObject, C) -> ToolDecision)?,
        idempotencyKey: ((JsonObject, C) -> String)?,
        approval: ToolApproval<JsonObject, C>?,
        retry: ToolRetryPolicy,
        parallel: Boolean,
        handler: suspend (JsonObject, C, String) -> ToolContent,
    ) {
        val keyOf = idempotencyKey
        if (writes && retry is ToolRetryPolicy.Transient && keyOf == null) throw retryRepeatsWrite(name, "arguments")
        register(
            Tool(
                name = name,
                description = description,
                parameters = parameters,
                writes = writes,
                hasAllow = allow != null,
                hasIdempotencyKey = keyOf != null,
                retry = retry,
                parallel = parallel,
                guard = allow?.let { check ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        try {
                            when (val decision = check(arguments, context as C)) {
                                ToolDecision.Allow -> null
                                is ToolDecision.Deny -> ToolDeniedException(name, decision.reason)
                            }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            allowCheckFailed(name, e, "external tools fail closed")
                        }
                    }
                },
                idempotencyKeyOf = keyOf?.let { derive ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        derive(arguments, context as C)
                    }
                },
                approvalInputs = approval?.let { declared ->
                    { arguments, context ->
                        @Suppress("UNCHECKED_CAST")
                        declared.inputsOf(arguments, context as C) { it }
                    }
                },
                approvalReason = approval?.reasonOf { it },
                declaredApproval = approval,
                declaredOrigin = ToolOrigin.External,
            ) { arguments, context, key ->
                @Suppress("UNCHECKED_CAST")
                handler(arguments, context as C, key)
            },
        )
    }

    /** Adds previously built tools, for example imported external tools. */
    @ExperimentalKaitApi
    public fun addAll(tools: List<Tool>) {
        tools.forEach { add(it) }
    }

    /**
     * Adds a previously built [tool]; a name already registered throws [KaitConfigurationException] KAIT-E216. A
     * [Tool] does not carry its context type, so one built by a `ToolsBuilder` of another context type is accepted
     * and fails only when called: its handler or allow check gets this agent's context and throws
     * ClassCastException, which reaches the model as an error result or a denial.
     */
    public fun add(tool: Tool) {
        register(tool)
    }

    internal fun register(tool: Tool) {
        checkToolName(tool.name)
        requireUniqueName(tool.name)
        tools += tool
    }

    private fun requireUniqueName(name: String) {
        if (tools.none { it.name == name }) return
        throw KaitConfigurationException(
            "KAIT-E216",
            "Tool registration rejected: two tools are named '$name'. Give each tool a unique name; " +
                "the second one was not registered.",
        )
    }
}

/** True when [limit] is no usable bound on one run of a tool's handler: under 1 millisecond or over 24 hours. */
internal fun outOfToolTimeoutRange(limit: Duration): Boolean = limit < 1.milliseconds || limit > 24.hours

private fun checkToolTimeout(name: String, timeout: Duration?) {
    if (timeout == null || !outOfToolTimeoutRange(timeout)) return
    throw KaitConfigurationException(
        "KAIT-E216",
        "Tool '$name' was not registered: its timeout must be from 1 millisecond to 24 hours, or null to use the " +
            "agent's toolCallTimeout, but was $timeout.",
    )
}

internal val toolNamePattern = Regex("^[a-zA-Z0-9_-]{1,64}$")

/** KAIT-E135: tool [toolName] needs a person's approval and [path] cannot pause for one, so it did not run. */
internal fun approvalNeeded(toolName: String, path: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E135",
        "Tool '$toolName' needs a person's approval (declared with requireApproval), and $path cannot pause for " +
            "one, so it did not run. Run the turn with agent.start(message, context, runId, conversationId, owner), " +
            "which returns Turn.AwaitingApproval when it pauses, and continue it with agent.resume(runId, context, " +
            "owner, decisions), owner = TurnOwner(principal, tenant) from the authenticated session; in a run scope, " +
            "call the tool with callAfterApproval.",
    )

internal fun retryRepeatsWrite(name: String, input: String): KaitConfigurationException =
    KaitConfigurationException(
        "KAIT-E209",
        "Write tool '$name' declares tool retry with repeat = WriteRepeat.NewWrite, so a retry could " +
            "duplicate the write. Pass idempotencyKey = { $input, context -> ... } returning a stable key " +
            "derived from the call, or use ToolRetryPolicy.Never.",
    )

internal fun checkToolName(name: String) {
    if (toolNamePattern.matches(name)) return
    val suggestion = name.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(64)
    val rename = if (suggestion.isEmpty()) "Pass a non-empty name" else "Rename it, for example to '$suggestion'"
    throw KaitConfigurationException(
        "KAIT-E213",
        "Tool name '$name' is not allowed: Kait tool names must match ^[a-zA-Z0-9_-]{1,64}$ " +
            "(ASCII letters, digits, underscore and hyphen, 1 to 64 characters) so a tool " +
            "registers the same way on every provider. $rename.",
    )
}

internal val toolJson: Json = Json {
    isLenient = true
}

/**
 * Not for direct use: the value-returning [ToolsBuilder] overloads call it, so it stays in the binary interface. The
 * serializer of an [Output], or null for a [ToolContent], which is not encoded.
 */
@PublishedApi
internal inline fun <reified Output> toolOutputSerializer(): KSerializer<Output>? =
    if (typeOf<Output>().classifier == ToolContent::class) null else serializer<Output>()

/** Not for direct use: the value-returning [ToolsBuilder] overloads call it, so it stays in the binary interface. */
@PublishedApi
@ExperimentalKaitApi
internal fun <Output> toolContentOf(serializer: KSerializer<Output>?, value: Output): ToolContent =
    if (serializer == null) value as ToolContent else ToolContent(encodeToolOutput(serializer, value))

/** Not for direct use: code compiled before a tool could return a [ToolContent] calls it, so it stays in the binary interface. */
@PublishedApi
internal fun <Output> encodeToolOutput(serializer: KSerializer<Output>, value: Output): String =
    when (value) {
        is String -> value
        // The model may call another tool with a number it reads here, so JSON keeps its numbers as written.
        is JsonElement -> @Suppress("UNCHECKED_CAST") toolJson.encodeToString(serializer, numbersAsWritten(value) as Output)
        else -> toolJson.encodeToString(serializer, value)
    }

/** [element] with each number as it was written, 19.90 as 19.90, where the encoder writes the number it reads as. */
@OptIn(ExperimentalSerializationApi::class)
internal fun numbersAsWritten(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.mapValues { numbersAsWritten(it.value) })
    is JsonArray -> JsonArray(element.map(::numbersAsWritten))
    is JsonPrimitive -> if (!element.isString && jsonNumber.matches(element.content)) JsonUnquotedLiteral(element.content) else element
}

private val jsonNumber = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

/** The input of a tool that takes no arguments: an object with no properties. */
@Serializable
internal class NoToolArguments

/** Denial for an allow check that threw: the model sees a fixed reason; [failure] stays on the cause for listeners. */
internal fun allowCheckFailed(name: String, failure: Exception, closed: String): ToolDeniedException =
    ToolDeniedException(name, "allow check failed; $closed", restriction = null, cause = failure)

/**
 * The text a model reads for a failed tool call by default: a [ToolException]'s own message, which its author wrote
 * for the model or which says what was wrong with the arguments, and for any other failure a fixed text with the
 * tool's name and KAIT-E104, never the exception's message, which can carry hosts, SQL or keys.
 */
internal fun defaultToolErrorText(toolName: String, error: Throwable): String =
    if (error is ToolException) "Error: ${error.message}" else "Error: KAIT-E104: ${withheldToolFailure(toolName, "failed")}"

/** A tool failure's model text that says [what] happened to tool [toolName] and withholds the exception's message. */
internal fun withheldToolFailure(toolName: String, what: String): String =
    "Tool '$toolName' $what; the details are kept from the model. Try another way, or tell the user it failed."

internal fun <Input> decodeToolInput(
    name: String,
    serializer: KSerializer<Input>,
    arguments: JsonObject,
): Input = try {
    toolJson.decodeFromJsonElement(serializer, arguments)
} catch (e: Exception) {
    throw ToolException(
        name,
        "Could not parse arguments for tool '$name': ${cleanDecoderMessage(e.message)}",
        e as? IllegalArgumentException ?: IllegalArgumentException(e.message, e),
    )
}
