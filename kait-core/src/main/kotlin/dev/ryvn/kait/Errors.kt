package dev.ryvn.kait

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@RequiresOptIn(
    message = "This API is experimental and may change before 1.0.",
    level = RequiresOptIn.Level.ERROR,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION, AnnotationTarget.CLASS, AnnotationTarget.PROPERTY)
public annotation class ExperimentalKaitApi

public enum class RunOutcome {
    BudgetExceeded,
    ProviderFailure,
    ToolFailure,
    InvalidOutput,
    CheckpointFailure,
    CleanupFailure,
    PolicyRejected,
    AwaitingApproval,
    ModelRefusal,
    ConfigurationError,
}

public sealed class KaitException(
    message: String,
    cause: Throwable? = null,
    public open val outcome: RunOutcome = RunOutcome.ProviderFailure,
    public open val code: String = "KAIT-E100",
) : Exception(message, cause)

public class ProviderException(
    public val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, code = "KAIT-E301")

public class RateLimitException(
    public val retryAfter: Duration = 1.seconds,
    message: String = "Rate limited by provider; retry after $retryAfter.",
    cause: Throwable? = null,
) : KaitException(message, cause, code = "KAIT-E302")

public class ToolException(
    public val toolName: String,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ToolFailure, "KAIT-E104")

public class MaxStepsExceededException(
    public val maxSteps: Int,
    public val usage: Usage = Usage(),
    public val messages: List<Message> = emptyList(),
    public val completedToolCalls: List<String> = emptyList(),
) : KaitException(
    "Agent did not finish within $maxSteps steps " +
        "(${completedToolCalls.size} tool call(s) completed, " +
        "${usage.inputTokens + usage.outputTokens} tokens used). " +
        "Raise maxSteps or simplify the task; partial progress is on " +
        "exception.messages, exception.usage, and exception.completedToolCalls.",
    outcome = RunOutcome.BudgetExceeded,
    code = "KAIT-E101",
)

public class LimitExceededException(
    message: String,
) : KaitException(message, outcome = RunOutcome.BudgetExceeded, code = "KAIT-E102")

public class CleanupTimeoutException(
    public val timeout: Duration,
    cause: Throwable? = null,
) : KaitException(
    "afterAgent cleanup did not finish within $timeout. Shorten cleanup " +
        "hooks or raise cleanupTimeout in createAgent { cleanupTimeout = ... }.",
    cause,
    RunOutcome.CleanupFailure,
    "KAIT-E107",
)

public enum class StructuredOutputFailure {
    Parse,
    Schema,
    Domain,
    Truncated,
    RepairsExhausted,
}

/** [rawReply] is the model's last reply, kept off [message] so logs stay clean. */
public class StructuredOutputException(
    message: String,
    cause: Throwable? = null,
    public val kind: StructuredOutputFailure = StructuredOutputFailure.Parse,
    public val causeKind: StructuredOutputFailure = kind,
    public val attempts: Int = 1,
    public val field: String? = null,
    public val rawReply: String? = null,
) : KaitException(message, cause, RunOutcome.InvalidOutput, "KAIT-E105")

public class CheckpointException(
    public val result: AgentResult,
    message: String,
    cause: Throwable? = null,
    public val uncertain: Boolean = true,
) : KaitException(message, cause, RunOutcome.CheckpointFailure, "KAIT-E106")

public class KaitTimeoutException(
    public val timeout: Duration,
    cause: Throwable? = null,
    public val perModelCall: Boolean = false,
) : KaitException(
    if (perModelCall) {
        "Model call timed out after $timeout (modelCallTimeout, per attempt; " +
            "retries included in the attempt count). Raise modelCallTimeout " +
            "in createAgent { modelCallTimeout = ... }, set it to null to " +
            "bound only the whole run, or reduce retries."
    } else {
        "Agent run timed out after $timeout. Raise timeout in createAgent " +
            "{ timeout = ... }, set timeout = null to disable it, or shorten the task."
    },
    cause,
    RunOutcome.BudgetExceeded,
    "KAIT-E103",
)

public class AnswerRejectedException(
    public val feedback: String,
    public val attempts: Int,
    public val messages: List<Message> = emptyList(),
) : KaitException(
    "KAIT-E121: The model's answer was rejected $attempts time(s) and " +
        "maxReasks is exhausted. Last feedback: $feedback. Raise maxReasks " +
        "in createAgent { maxReasks = ... }, loosen the afterModel check, " +
        "or handle AnswerRejectedException with a fallback answer.",
    outcome = RunOutcome.InvalidOutput,
    code = "KAIT-E121",
)

public class KaitConfigurationException(
    override val code: String,
    message: String,
    cause: Throwable? = null,
) : KaitException("$code: $message", cause, RunOutcome.ConfigurationError, code)

public class ToolAuthorizationException(
    public val toolName: String,
    message: String = "Authorization denied for write capability '$toolName', " +
        "so it was not executed. Check the authorization policy and the " +
        "caller's permissions; do not retry without changed permissions.",
    cause: Throwable? = null,
) : KaitException(
    "KAIT-E109: $message",
    cause,
    RunOutcome.PolicyRejected,
    "KAIT-E109",
)

public class ToolApprovalDeniedException(
    public val toolName: String,
    message: String = "Approval denied for write capability '$toolName', " +
        "so it was not executed. Ask the approver again only with new " +
        "information, or choose a read-only alternative.",
    cause: Throwable? = null,
) : KaitException("KAIT-E110: $message", cause, RunOutcome.PolicyRejected, "KAIT-E110")

public class ToolDeniedException(
    public val toolName: String,
    public val reason: String,
) : KaitException(
    "KAIT-E114: Tool '$toolName' was denied: $reason. The tool was not executed; " +
        "change the request or the check that denied it, do not retry unchanged.",
    outcome = RunOutcome.PolicyRejected,
    code = "KAIT-E114",
)

public class ModelRefusalException(
    public val refusal: String,
) : KaitException(
    "KAIT-E117: The model refused the request: $refusal " +
        "Rephrase the request or handle the refusal in the caller; " +
        "the refusal is on exception.refusal and was not returned " +
        "as answer text.",
    outcome = RunOutcome.ModelRefusal,
    code = "KAIT-E117",
)
