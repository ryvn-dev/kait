package dev.ryvn.kait

import kotlin.time.Duration

public class ToolTimeoutException(
    public val toolName: String,
    public val timeout: Duration,
) : KaitException(
    "Tool '$toolName' did not finish within $timeout. Make the tool faster or give it more time " +
        "with toolTimeoutMiddleware(perTool = mapOf(\"$toolName\" to ...)).",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E113",
)
