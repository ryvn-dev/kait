package dev.ryvn.kait

import kotlin.time.Duration

/** A tool call, or one run of its handler, exceeded its time bound (KAIT-E113). */
public class ToolTimeoutException(
    /** Name of the tool involved in this failure. */
    public val toolName: String,
    /** Tool time bound that was exceeded. */
    public val timeout: Duration,
) : KaitException(
    "Tool '$toolName' did not finish within $timeout. Make the tool faster or give it more time: " +
        "toolTimeoutMiddleware(perTool = mapOf(\"$toolName\" to ...)) bounds the whole call, and the tool's own " +
        "timeout = ..., or else createAgent { toolCallTimeout = ... }, each run of the handler.",
    outcome = RunOutcome.ToolFailure,
    code = "KAIT-E113",
)
