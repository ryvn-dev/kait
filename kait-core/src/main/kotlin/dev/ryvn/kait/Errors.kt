package dev.ryvn.kait

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public enum class RunOutcome {
    Success,
    Cancelled,
    BudgetExceeded,
    ProviderFailure,
    NeedsHuman,
    ToolFailure,
    InvalidOutput,
    CheckpointFailure,
    CleanupFailure,
}

public sealed class KaitException(
    message: String,
    cause: Throwable? = null,
    public open val outcome: RunOutcome = RunOutcome.ProviderFailure,
) : Exception(message, cause)

public class ProviderException(
    public val statusCode: Int?,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause)

public class RateLimitException(
    public val retryAfter: Duration = 1.seconds,
    message: String = "Rate limited by provider; retry after $retryAfter.",
    cause: Throwable? = null,
) : KaitException(message, cause)

public class ToolException(
    public val toolName: String,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.ToolFailure)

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
)

public class LimitExceededException(
    message: String,
) : KaitException(message, outcome = RunOutcome.BudgetExceeded)

public class NeedsHumanException(
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.NeedsHuman)

public class CleanupTimeoutException(
    public val timeout: Duration,
    cause: Throwable? = null,
) : KaitException(
    "afterAgent cleanup did not finish within $timeout. Shorten cleanup " +
        "hooks or raise cleanupTimeout in createAgent { cleanupTimeout = ... }.",
    cause,
    RunOutcome.CleanupFailure,
)

public class StructuredOutputException(
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.InvalidOutput)

public class CheckpointException(
    public val result: AgentResult,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause, RunOutcome.CheckpointFailure)

public class KaitTimeoutException(
    public val timeout: Duration,
    cause: Throwable? = null,
) : KaitException(
    "Agent run timed out after $timeout. Raise timeout in createAgent " +
        "{ timeout = ... }, set timeout = null to disable it, or shorten the task.",
    cause,
    RunOutcome.BudgetExceeded,
)
