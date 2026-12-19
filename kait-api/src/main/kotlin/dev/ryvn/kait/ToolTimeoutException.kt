package dev.ryvn.kait

import kotlin.time.Duration

/** A tool exceeded its time bound (KAIT-E113). */
public class ToolTimeoutException(
    /** Name of the tool involved in this failure. */
    public val toolName: String,
    /** Tool time bound that was exceeded. */
    public val timeout: Duration,
) : KaitException(
    "Tool '$toolName' did not finish within $timeout. Make the tool faster or give it more time " +
        "with toolTimeoutMiddleware(perTool = mapOf(\"$toolName\" to ...)).",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E113",
)
