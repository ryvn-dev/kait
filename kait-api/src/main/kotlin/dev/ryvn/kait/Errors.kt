package dev.ryvn.kait

import kotlin.time.Duration

@RequiresOptIn(
    message = "This API is experimental and may change before 1.0.",
    level = RequiresOptIn.Level.ERROR,
)
/**
 * Marks API that may change before 1.0. Using it without an opt-in is a compile error (ERROR level). Opt in for a whole
 * module with the compiler option `-opt-in=dev.ryvn.kait.ExperimentalKaitApi`, in `build.gradle.kts`
 * `kotlin { compilerOptions { optIn.add("dev.ryvn.kait.ExperimentalKaitApi") } }`, or for one file or declaration with
 * `@OptIn(ExperimentalKaitApi::class)`. The marker is kept in class files (BINARY retention) and can mark a function,
 * class, or property only, not a typealias, constructor, or parameter.
 */
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
public annotation class ExperimentalKaitApi

/** Coarse classification of how a run ended, carried by [KaitException]. */
public enum class RunOutcome {
    /** A step, limit, timeout, or budget ceiling stopped the run. */
    BudgetExceeded,
    /** The model provider failed. */
    ProviderFailure,
    /** A tool failed. */
    ToolFailure,
    /** Model output was invalid or rejected. */
    InvalidOutput,
    /** Saving conversation history failed. */
    CheckpointFailure,
    /** afterAgent cleanup failed or timed out. */
    CleanupFailure,
    /** A tool call or guardrail rejected the work. */
    Rejected,
    /** The model refused the request. */
    ModelRefusal,
    /** Invalid configuration or API misuse. */
    ConfigurationError,
    /** A write may have taken effect, but its outcome is not known. */
    UnknownOutcome,
}

/** Where every code of Kait has an entry; the anchor is the code in lower case. */
private const val ERRORS_PAGE = "https://ryvn-dev.github.io/kait/errors/"

private val kaitErrorCode = Regex("""KAIT-E\d{3}""")

/**
 * Base of all Kait failures; [message] starts with the stable [code]. Every subclass passes its own [outcome] and
 * [code]: neither has a default, so a new failure cannot be misclassified silently. Public subclass constructors take
 * their domain fields first, then `message`, then `cause`, then optional extras.
 */
public sealed class KaitException(
    message: String,
    cause: Throwable? = null,
    /** Coarse run-outcome classification of this failure. */
    public open val outcome: RunOutcome,
    /** Stable error code, prefixed to the message, such as `KAIT-E104`. */
    public open val code: String,
) : Exception(
    if (message.startsWith("$code: ")) message else "$code: $message",
    cause,
) {
    /** What the run that failed with this said of its calls; one value, so a reader never sees half of it. */
    @Volatile
    @Transient
    @ExperimentalKaitApi
    internal var calls: FailedRunCalls? = null

    /**
     * Experimental: the tool calls that were over when the run failed with this exception, as [AgentResult.toolCalls]
     * lists them for one that completed, and with the same rules: read it before you ask for the work again. Empty, with
     * [allToolCallsRecorded] false, for an exception that no run of an agent ended with. A run that ended with an
     * exception of another type, such as a cancellation, has no list anywhere but in its execution store.
     */
    @ExperimentalKaitApi
    public val toolCalls: List<RunToolCall> get() = calls?.toolCalls.orEmpty()

    /**
     * Experimental: whether [toolCalls] holds every call of the failed run that was over. When it is false, read the
     * stored run instead of taking a call that is not listed for one that was not made.
     */
    @ExperimentalKaitApi
    public val allToolCallsRecorded: Boolean get() = calls?.allRecorded == true

    /**
     * The class and [message], as for every exception, then the address of the entry of [code] when it is one of Kait's
     * own. `printStackTrace` prints this text. [message] leaves the address out: models read it and stores keep it.
     */
    override fun toString(): String {
        val text = super.toString()
        if (!kaitErrorCode.matches(code)) return text
        return "$text${if (text.last() in ".!?") "" else "."} See $ERRORS_PAGE#${code.lowercase()}"
    }
}

/** The calls of a failed run, and whether they are [allRecorded]. */
@ExperimentalKaitApi
internal class FailedRunCalls(val toolCalls: List<RunToolCall>, val allRecorded: Boolean)

/**
 * Provider call failed (KAIT-E301). Retried, and marked retryable by the Ktor routes, when [statusCode] is null, 408,
 * 409 or 5xx, unless the provider answered that itself ([shouldRetry]). Any other status is not: `openAi(...)` reports
 * an HTTP 429 for an exhausted quota (`insufficient_quota`), or one the provider says not to retry, as this exception
 * with status 429, because retrying fails the same way; other 429s are [RateLimitException]. A provider adapter that
 * read such headers builds it with [providerFailure].
 */
public class ProviderException(
    /**
     * HTTP status from the provider. Null when no response arrived, when the reply could not be read, or when a
     * response that had already started (status 200) carried an error the provider marks as transient. An error carried in a 200 response that will fail
     * the same way again, such as an invalid key or too long a prompt, keeps that 200, so it is not retried.
     */
    public val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ProviderFailure, "KAIT-E301") {
    internal var retryHint: Duration? = null
    internal var retryAnswer: Boolean? = null
    internal var providerCallId: String? = null

    /**
     * Experimental: how long the provider asked to wait before the next request, read from its `Retry-After` header,
     * or null when it named no wait. Only [providerFailure] sets it. The built-in retry waits this long before retrying
     * a failure it retries anyway, and does not retry when it is over its `maxRetryAfter` or would outlive the run;
     * the wait never makes another status retryable.
     */
    @ExperimentalKaitApi
    public val retryAfter: Duration? get() = retryHint

    /**
     * Experimental: whether the provider said to send the same request again, read from its `x-should-retry` header, or
     * null when it did not say. Only [providerFailure] sets it. True makes the built-in retry repeat the call whatever
     * [statusCode] is, still within `maxRetries`; false stops it for a status it would retry.
     */
    @ExperimentalKaitApi
    public val shouldRetry: Boolean? get() = retryAnswer

    /**
     * Experimental: the provider's own id of the failed call, read from its request id header, or null when it sent
     * none. Only [providerFailure] sets it. Quote it to the provider's support; Kait's log lines about the failure name
     * it, and it never reaches the model or a span.
     */
    @ExperimentalKaitApi
    public val requestId: String? get() = providerCallId
}

/**
 * Experimental: a [ProviderException] with [statusCode], [message] and [cause] for a provider adapter that read more
 * from the response: [retryAfter], the wait the provider asked for, [shouldRetry], its answer to whether the same
 * request may be sent again, and [requestId], its id of the call. Each is null when the provider did not say. A
 * negative [retryAfter] throws IllegalArgumentException.
 */
@ExperimentalKaitApi
public fun providerFailure(
    statusCode: Int?,
    message: String,
    retryAfter: Duration?,
    cause: Throwable? = null,
    shouldRetry: Boolean? = null,
    requestId: String? = null,
): ProviderException {
    require(retryAfter == null || !retryAfter.isNegative()) {
        "providerFailure retryAfter must not be negative, but was $retryAfter; pass Duration.ZERO to retry at once, or null when the provider named no wait."
    }
    return ProviderException(statusCode, message, cause).also {
        it.retryHint = retryAfter
        it.retryAnswer = shouldRetry
        it.providerCallId = requestId
    }
}

/** Provider rate limit hit (KAIT-E302); retry after [retryAfter] when the provider said how long to wait. */
public class RateLimitException(
    /** Delay the provider asked for before retrying, or null (the default) when it gave none or none could be read. */
    public val retryAfter: Duration? = null,
    message: String = "Rate limited by provider; " +
        (if (retryAfter == null) "it gave no retry delay" else "retry after $retryAfter") +
        ". Send fewer requests, or raise the limit with the provider.",
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ProviderFailure, "KAIT-E302")

/** A tool failed with nothing taking effect, or its arguments could not be parsed (KAIT-E104). Throw this from a write handler only when the write did not happen; any other exception is an unknown outcome (KAIT-E123). */
public class ToolException @JvmOverloads constructor(
    /** Name of the tool involved in this failure. */
    public val toolName: String,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ToolFailure, "KAIT-E104")

/**
 * Run used all [maxSteps] rounds without a final answer (KAIT-E101). The message names the tools the last rounds asked
 * for and which of those calls the model read an error for, never their arguments or results; [messages] has the whole
 * run. A raised limit helps only when every round made progress.
 */
public class MaxStepsExceededException(
    /** The maxSteps limit this run reached without finishing. */
    public val maxSteps: Int,
    /** Tokens the run used before it stopped. */
    public val usage: Usage = Usage(),
    /** Messages of the run when it stopped, oldest first. */
    public val messages: List<Message> = emptyList(),
    /**
     * Names of the tool calls that ran before the step limit, in the order the model asked for them, one entry per
     * call; "completed" says that the call is over, not that it succeeded. A failed call is in it, and so is a write
     * whose outcome is unknown (KAIT-E123). A call with the outcome `Rejected` is left out (from a truncated reply,
     * unknown, with invalid arguments, denied, over a call limit, or refused by its own handler with
     * [ToolDeniedException]), and so is one that a `wrapToolCall` middleware answered without calling the tool. Neither
     * is counted in the message. docs/completed-tool-calls.md says what to use it for.
     */
    public val completedToolCalls: List<String> = emptyList(),
) : KaitException(
    maxStepsMessage(maxSteps, usage, messages, completedToolCalls.size),
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E101",
)

private fun maxStepsMessage(maxSteps: Int, usage: Usage, messages: List<Message>, ran: Int): String {
    val asked = lastToolRounds(messages).joinToString("; ")
    return "The model used all $maxSteps round(s) that maxSteps allows without a final answer, so the run was stopped. " +
        (if (asked.isEmpty()) "" else "The last rounds with tool calls asked for: $asked. ") +
        "$ran tool call(s) ran, ${usage.totalTokens} tokens used. " +
        "Read exception.messages: a failing tool or a repeated call needs its cause fixed; raise maxSteps in " +
        "createAgent { } only when every round made progress. Calls that ran are not undone: see exception.completedToolCalls."
}

private const val NAMED_ROUNDS = 3

private const val NAMED_CALLS = 3

/** The tools each of the last rounds since the last user message asked for, with what the model read for each call. */
private fun lastToolRounds(messages: List<Message>): List<String> {
    val run = messages.drop(messages.indexOfLast { it is Message.User } + 1)
    return run.withIndex()
        .filter { (_, message) -> message is Message.Assistant && message.toolCalls.isNotEmpty() }
        .takeLast(NAMED_ROUNDS)
        .map { (index, message) ->
            val answers = run.drop(index + 1).takeWhile { it !is Message.Assistant }
                .filterIsInstance<Message.ToolOutput>().associateBy { it.toolCallId }
            val calls = (message as Message.Assistant).toolCalls.map { call ->
                val name = if (toolNamePattern.matches(call.name)) call.name else "a name no tool can have"
                val answer = answers[call.id]
                name + if (answer == null) " (no result)" else if (answer.isError) " (error)" else ""
            }.distinct()
            val more = calls.size - NAMED_CALLS
            calls.take(NAMED_CALLS).joinToString() + if (more > 0) " and $more more" else ""
        }
}

/** A configured call limit was exceeded (KAIT-E102). */
public class LimitExceededException(
    message: String,
) : KaitException(message, outcome = RunOutcome.BudgetExceeded, code = "KAIT-E102")

/** afterAgent cleanup exceeded its bound (KAIT-E107). */
public class CleanupTimeoutException(
    /** Timeout bound that was exceeded. */
    public val timeout: Duration,
    cause: Throwable? = null,
) : KaitException(
    "afterAgent cleanup did not finish within $timeout. Shorten cleanup " +
        "hooks or raise cleanupTimeout in createAgent { cleanupTimeout = ... }.",
    cause,
    RunOutcome.CleanupFailure,
    "KAIT-E107",
)

/** Why structured output parsing or validation failed. */
public enum class StructuredOutputFailure {
    /** Reply was not parseable as the target type. */
    Parse,
    /** Reply violated the target schema. */
    Schema,
    /** Reply parsed but failed domain validation. */
    Domain,
    /** Reply was cut off before completion. */
    Truncated,
    /** Repair attempts ran out; see causeKind for the original failure. */
    RepairsExhausted,
}

/** Structured output invalid after any repairs (KAIT-E105, outcome `InvalidOutput`); [rawReply] is the model's last reply, kept off [message] so logs stay clean. */
public class StructuredOutputException(
    /** Final failure kind after any repair attempts. */
    public val kind: StructuredOutputFailure = StructuredOutputFailure.Parse,
    message: String,
    cause: Throwable? = null,
    /** Failure kind of the first invalid reply. */
    public val causeKind: StructuredOutputFailure = kind,
    /** Number of attempts made before giving up or being rejected. */
    public val attempts: Int = 1,
    /** Offending field name when known, else null. */
    public val field: String? = null,
    /** Last raw model reply, kept off the message; null when unavailable. */
    public val rawReply: String? = null,
) : KaitException(message, cause, RunOutcome.InvalidOutput, "KAIT-E105")

/**
 * Saving conversation history failed (KAIT-E106); the answer is on [result]. A turn that was started with `start` keeps
 * its state, so `resume` it once the checkpointer works. A resumed turn throws it too when it stopped where its history
 * save or its `afterAgent` hooks may already have happened: neither is repeated.
 */
public class CheckpointException(
    /** The run's completed result, whose history could not be saved, or may or may not have been. */
    public val result: AgentResult,
    message: String,
    cause: Throwable? = null,
    /** True when the save may or may not have landed; default true. */
    public val uncertain: Boolean = true,
) : KaitException(message, cause, RunOutcome.CheckpointFailure, "KAIT-E106")

/** Run or single model call timed out (KAIT-E103); [perModelCall] tells which. */
public class KaitTimeoutException private constructor(
    message: String,
    /** Timeout bound that was exceeded. */
    public val timeout: Duration,
    cause: Throwable?,
    /** True when modelCallTimeout fired, false for the whole-run timeout; default false. */
    public val perModelCall: Boolean,
) : KaitException(message, cause, RunOutcome.BudgetExceeded, "KAIT-E103") {
    /** The run's [timeout], or with [perModelCall] one model call's. */
    public constructor(timeout: Duration, cause: Throwable? = null, perModelCall: Boolean = false) : this(
        if (perModelCall) {
            "Model call timed out after $timeout (modelCallTimeout bounds " +
                "each provider request, or the wait for each stream chunk on " +
                "a stream; retries are separate attempts). Raise it in createAgent " +
                "{ modelCallTimeout = ... }; it also bounds calls made through " +
                "KaitRun.callModel, such as the summary call. Set it to null to " +
                "bound only the whole run, or reduce retries."
        } else {
            runTimeoutMessage(timeout, "")
        },
        timeout,
        cause,
        perModelCall,
    )

    /**
     * Experimental: a copy for the expiry of a bound that is not the agent's, such as a timeout passed to one call.
     * [bound] names what timed out and opens the message; [advice] is one sentence or more that says what was cut off
     * and where this bound is set. The agent's `timeout` is not named, and [perModelCall] is false.
     */
    @ExperimentalKaitApi
    public fun withBound(bound: String, advice: String): KaitTimeoutException =
        KaitTimeoutException("$bound timed out after $timeout. $advice", timeout, cause, false)

    /**
     * Experimental: a copy of this whole-run timeout whose message says what it cut off. [stillRunning] is a clause
     * such as "tool 'find_hotel' was still running" that names the call and its own time limit, never its arguments.
     * The timeout of a single model call is returned as it is.
     */
    @ExperimentalKaitApi
    public fun withStillRunning(stillRunning: String): KaitTimeoutException =
        if (perModelCall) {
            this
        } else {
            KaitTimeoutException(runTimeoutMessage(timeout, " while $stillRunning"), timeout, cause, perModelCall)
        }
}

private fun runTimeoutMessage(timeout: Duration, circumstance: String): String =
    "Agent run timed out after $timeout$circumstance. Raise timeout in createAgent " +
        "{ timeout = ... }, set timeout = null to disable it, or shorten the task."

/** afterModel rejected the answer and reasks ran out (KAIT-E121). */
public class AnswerRejectedException(
    /** Last rejection feedback given to the model, or the denial reason. */
    public val feedback: String,
    /** Number of attempts made before giving up or being rejected. */
    public val attempts: Int,
    /** Messages of the run when it stopped, oldest first. */
    public val messages: List<Message> = emptyList(),
) : KaitException(
    "The application's afterModel check rejected the model's answer $attempts time(s), more than maxReasks allows, so " +
        "the run ended without an answer. Read the last feedback on exception.feedback: change the prompt or the check " +
        "when the model cannot satisfy it, raise maxReasks in createAgent { maxReasks = ... } when more tries help, or " +
        "handle AnswerRejectedException with a fallback answer.",
    outcome = RunOutcome.InvalidOutput,
    code = "KAIT-E121",
)

/**
 * Invalid configuration or API misuse (outcome `ConfigurationError`); [code] names the rule, and docs/errors.md has
 * an entry for each with what to do:
 *
 * - Misuse during a run: KAIT-E118 (blank idempotency key), E119 (a call changed after the gate), E120 (a handler
 *   called twice), E122 (reask misuse), E125 (`callModel` or a run scope port outside its run), E134 (an admitted call
 *   executed twice), E146 (a write in the block of a read step), E149 (an agent asked for a conversation by code of its own
 *   run that holds it), E215 (an operation id reused for a different call), E218 (a `WriteRepeat.NewWrite` tool called
 *   outside a durable step of a scope with a store).
 * - A message with files: E150 (a file over a limit of the agent, of a type it does not allow, or that cannot be read; the
 *   run did not start), E212 (a file or another content part the model's provider cannot send).
 * - Durable and read steps: E132 (a recorded result that cannot be read, or a result that cannot be encoded), E133 (a
 *   record bound to other input than the call's `boundTo`, or of another kind of step), E254 (a turn step in the block
 *   of a durable step), E255 (the turn of a turn step continued or ended without that step).
 * - Turns and approvals: E135 (a tool that needs a person's approval reached by a call that cannot pause), E137 (a
 *   resume of a run no turn started), E138 (turn state that cannot be read), E139 (a decision for an approval the run
 *   does not have or no longer waits for), E140 and E142 (changed arguments the approval cannot take, or over the
 *   argument limits), E219 (a runtime without turns), E220 (no execution store), E221 (resumed under another agent
 *   setup), E222 (no owner), E223 (a store that does not record changed arguments), E253 (a store that keeps no note).
 * - Stored runs: E245 (a store that does not list its runs), E252 (a store that takes no requests to stop one).
 * - Setup rejected before it runs: E207 (schema root), E209 (a transient retry under `WriteRepeat.NewWrite`), E210
 *   (history without a checkpointer, or a durable call without a store), E211 (external write without `allow` or an
 *   idempotency key choice), E213 (tool name), E214 (retry settings), E216 (agent
 *   builder settings), E224 and E225 (OpenAI base URL and key), E226 (kait-ktor install and routes), E229 (pinned MCP
 *   tools), E230 (a database kait-tools-sql cannot open read-only), E239 (a `readChildren` call kait-strategies
 *   refuses), E240 to E244 (kait-tools-code: E240 no answer from Docker, E241 a daemon without a needed condition, E242
 *   the image, E243 a container that is not what was asked, E244 the results directory).
 * - Uploaded files: E231 (a wrong path, or no SQLite driver, for kait-tools-sheets), E232 (a workbook or CSV file it
 *   cannot read), E233 (one over a limit), E234 (an import that put no database in place); E235 (a PDF kait-rag-pdf
 *   cannot open without a password), E236 (a damaged one), E237 (one over a limit), E238 (one without any text).
 * - Stored data: E217 (tables or rows a JDBC store cannot read), E227 (conversation versions it cannot trust), E228 (a
 *   run record it cannot write or read), E246 (a store that keeps no configurations of its runs),
 *   E251 (a store that does not read the whole tool output its wrapped store keeps), E259 (content a store's codec
 *   could not encode or decode, or that another codec wrote), E257 (a connection a transaction step cannot use).
 * - Files: E247 (a file to keep, no `fileStore` set and an execution store that offers none), E265 (`toolFile`
 *   outside a tool handler of a run, or `messageFile` outside a model call of one).
 * - An index in a LangChain4j store: E260 (a store that does not apply a metadata filter), E261 (segments the index did not
 *   store).
 * - Limits over every run: E248 (a tool with one reached by a call that has no step), E249 (a store that does not count),
 *   E250 (a key that cannot name a total).
 * - Tool search: E262 (a `ToolMatcher` that returned a tool it was not given).
 * - Document tools: E280 (an ability asked of kait-rag's `searchTools` that the index does not have).
 * - Tests: E256 (a baseline file of kait-test's `verifyWrites` that this version cannot read), E258 (a file of promises that
 *   kait-test cannot read).
 */
public class KaitConfigurationException(
    override val code: String,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ConfigurationError, code)

/**
 * Tool call denied at the gate and not executed (KAIT-E114). When an `allow` check or a restriction threw, [reason]
 * is a fixed text the model may see and the exception is the [cause], for listeners and logs only; a runtime built on
 * `kait-api` passes it to the four-argument constructor.
 */
public class ToolDeniedException(
    /** Name of the tool involved in this failure. */
    public val toolName: String,
    /** Human-readable reason naming the fix or the denial cause. */
    public val reason: String,
    /** Name of the restriction that denied the call, or null for the tool allow check. */
    public val restriction: String?,
    /** Failure of the check that denied the call, for listeners and logs; never shown to the model. */
    cause: Throwable?,
) : KaitException(
    "Tool '$toolName' was denied: $reason. The tool was not executed; " +
        "change the request or the check that denied it, do not retry unchanged.",
    cause = cause,
    outcome = RunOutcome.Rejected,
    code = "KAIT-E114",
) {
    /** Denial of [toolName] for [reason], by [restriction] or, when null, by the tool's allow check. */
    public constructor(toolName: String, reason: String, restriction: String? = null) :
        this(toolName, reason, restriction, null)
}

/**
 * Model refused the request (KAIT-E117); refusal text is not answer text. Also thrown, with a fixed text, when a typed
 * answer was expected and the provider's content filter cut the reply ([FinishReason.ContentFilter]).
 */
public class ModelRefusalException(
    /** Refusal text from the model, or Kait's own text when the content filter cut a typed answer. */
    public val refusal: String,
) : KaitException(
    "The model refused the request: $refusal " +
        "Rephrase the request or handle the refusal in the caller; " +
        "the refusal is on exception.refusal and was not returned " +
        "as answer text.",
    outcome = RunOutcome.ModelRefusal,
    code = "KAIT-E117",
)

/**
 * A write tool, or the block of a `durableStep`, may have taken effect, but no confirmed result arrived (KAIT-E123).
 * For a durable step [toolName] is the step's id, [intentId] is `<run id>:<step id>@<version>`, the [cause] is what the
 * block threw, and the step stays started until it is reconciled.
 */
public class UnknownToolOutcomeException(
    /** Name of the tool involved in this failure, or the id of the durable step. */
    public val toolName: String,
    /**
     * Stable intent/idempotency identity for reconciliation; never invent a new one to retry. Repeat the write under this
     * one only once the other system says that it did not take effect.
     */
    public val intentId: String,
    message: String = "Tool '$toolName' outcome is unknown for intent '$intentId'. " +
        "No result was recorded for this tool call, and it may have taken effect. " +
        "Do not retry under a new identity; query or reconcile intent '$intentId' first, and repeat the write under " +
        "it only once the other system says that it did not take effect.",
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.UnknownOutcome, "KAIT-E123") {
    /**
     * Experimental: the sentence a model reads as the call's error result, with what to do next. It is the same for every
     * tool: [message] and [intentId] are for a developer, and only the application can act on them.
     */
    @ExperimentalKaitApi
    public val forTheModel: String get() = UNKNOWN_FOR_THE_MODEL
}

/**
 * A durable step has a recorded failure in the execution store (KAIT-E127), so it is not run again. The block said
 * nothing took effect, or someone recorded a failure with `ExecutionStore.failStep`; Kait cannot check either, so ask
 * the other system by your idempotency key before running the work again.
 */
@ExperimentalKaitApi
public class DurableStepFailedException(
    /** Run the step belongs to. */
    public val runId: String,
    /** Step that failed. */
    public val step: StepKey,
    /** Recorded failure message. */
    public val recordedMessage: String,
) : KaitException(
    "Durable step '${step.id}' version ${step.version} of run '$runId' already failed: $recordedMessage " +
        "It is not run again. The block said nothing took effect or someone recorded a failure, and Kait " +
        "does not know whether its effect happened: check the other system, then reconcile, asking it by your " +
        "idempotency key before you run the work again.",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E127",
)

/**
 * The block of a read step ended, and the execution store refused or failed to record how (KAIT-E147): done, not stored,
 * and it may run again. This call returns no result, and unless [ExecutionStore.loadRun] shows the step as ended, the
 * next `readStep` call of it runs the block again, with every model call in it. The [cause] is what the store threw: a [StoreConnectionException], or an
 * [ExecutionConflictException] when another process moved the run on, finished it or holds its lease.
 */
@ExperimentalKaitApi
public class ReadStepNotStoredException(
    /** Run the step belongs to. */
    public val runId: String,
    /** Step whose end is not stored. */
    public val step: StepKey,
    cause: Throwable,
) : KaitException(
    "Read step '${step.id}' version ${step.version} of run '$runId' ran its block, but the execution store refused or " +
        "failed to record how it ended (${cause::class.simpleName}), so no result was returned. Unless loadRun shows the " +
        "step as ended, its next call runs the block again, model calls included. Find out from the cause what the store " +
        "said, then open the run again under the same run id.",
    cause,
    outcome = RunOutcome.CheckpointFailure,
    code = "KAIT-E147",
)

/** Why a read step is recorded as failed, for [ReadStepFailedException]. */
@ExperimentalKaitApi
public enum class ReadStepFailure {
    /** The block threw [ToolException] or [ToolDeniedException], which say that another attempt ends the same way. */
    Permanent,

    /** Every attempt the step's [ToolRetryPolicy.Transient] allows failed. */
    RetriesUsedUp,

    /** The block returned a value that the step's serializer cannot encode. */
    ResultNotEncodable,
}

/**
 * A read step has a recorded failure in the execution store (KAIT-E148), so its block is not run again. The call that
 * recorded it threw the block's own exception; every later call of the step throws this one.
 */
@ExperimentalKaitApi
public class ReadStepFailedException(
    /** Run the step belongs to. */
    public val runId: String,
    /** Step that failed. */
    public val step: StepKey,
    /** Why the step was recorded as failed. */
    public val failure: ReadStepFailure,
    /** What was recorded of the failure: a Kait exception's message, or the class of any other exception. */
    public val recordedMessage: String,
) : KaitException(
    "Read step '${step.id}' version ${step.version} of run '$runId' is recorded as failed ($failure), so its block was " +
        "not run again. A read step has no outside effect: once the cause is fixed, raise the step's version to run it " +
        "again. It failed with: $recordedMessage",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E148",
)
