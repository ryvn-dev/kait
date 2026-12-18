package dev.ryvn.kait

import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public sealed class KaitException(
    message: String,
    cause: Throwable? = null,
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
) : KaitException(message, cause)

public class MaxStepsExceededException(
    public val maxSteps: Int,
) : KaitException("Agent did not finish within $maxSteps steps. Raise maxSteps or simplify the task.")

public class LimitExceededException(
    message: String,
) : KaitException(message)

public class StructuredOutputException(
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause)

public class CheckpointException(
    public val result: AgentResult,
    message: String,
    cause: Throwable? = null,
) : KaitException(message, cause)

public class KaitTimeoutException(
    public val timeout: Duration,
    cause: Throwable? = null,
) : KaitException(
    "Agent run timed out after $timeout. Raise timeout in createAgent " +
        "{ timeout = ... }, set timeout = null to disable it, or shorten the task.",
    cause,
)
