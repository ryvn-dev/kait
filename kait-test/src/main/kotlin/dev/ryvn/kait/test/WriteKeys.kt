@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolAdmission
import kotlinx.serialization.json.JsonObject

/** One call of a write tool, for [assertSameWriteKey]: the model's [arguments] and the [context] the agent is called with. */
@ExperimentalKaitApi
public class WriteRequest(
    /** The arguments the model sends, as a JSON object. */
    public val arguments: JsonObject,
    /** The context the agent is called with; `Unit`, the default, for an agent that takes none. */
    public val context: Any? = Unit,
) {
    /**
     * A request with its arguments written as JSON text, such as `{"order":"7"}`; text that is not a JSON object throws
     * IllegalArgumentException.
     */
    public constructor(argumentsJson: String, context: Any? = Unit) : this(
        argumentsObject(argumentsJson) { "WriteRequest: the arguments text $it: $argumentsJson. Write an object, such as {\"order\":\"7\"}." },
        context,
    )

    override fun toString(): String = "WriteRequest(arguments=$arguments, context=$context)"
}

/**
 * Checks that [first] and [second], two requests for the same business write, get the same idempotency key from
 * [tool], so that the second is recognised as a repeat of the first. Change in [second] only what may differ between
 * two such requests, such as an optional argument, the wording of a note, or a session id in the context.
 *
 * The keys come from [Tool.admit]: the tool's `allow` check and key function run, and its handler does not. A tool that
 * needs a person's approval is compared the same way, and none is asked for.
 *
 * Throws AssertionError with both keys when they differ, when the tool refuses one of the requests, and for a tool that
 * declares no key, `WriteRepeat.NewWrite`, whose every call is a new write. A [tool] that is no write tool throws
 * IllegalArgumentException.
 */
@ExperimentalKaitApi
public suspend fun assertSameWriteKey(tool: Tool, first: WriteRequest, second: WriteRequest) {
    require(tool.writes) { "assertSameWriteKey: tool '${tool.name}' is a read tool, which has no write to repeat. Pass a tool declared with writeTool." }
    val firstKey = writeKey(tool, "first", first)
    val secondKey = writeKey(tool, "second", second)
    if (firstKey != secondKey) {
        throw AssertionError(
            "Tool '${tool.name}' gives two requests for the same write different idempotency keys, so the write would run twice.\n" +
                "  first:  \"$firstKey\" from ${first.arguments}\n" +
                "  second: \"$secondKey\" from ${second.arguments}\n" +
                "Build idempotencyKey only from what names the business write, such as an order id.",
        )
    }
}

private suspend fun writeKey(tool: Tool, which: String, request: WriteRequest): String {
    val key = when (val admission = tool.admit(request.arguments, request.context)) {
        is ToolAdmission.Admitted -> admission.declaredIdempotencyKey
        is ToolAdmission.NeedsApproval -> admission.declaredIdempotencyKey
        is ToolAdmission.Denied -> throw AssertionError(
            "Tool '${tool.name}' refused the $which request, so it has no key to compare: ${admission.error.message}. Pass " +
                "arguments and a context its allow check accepts.",
            admission.error,
        )
    }
    return key ?: throw AssertionError(
        "Tool '${tool.name}' declares no idempotency key (WriteRepeat.NewWrite), so every call is a new write. Declare " +
            "idempotencyKey = { input, context -> ... } on the tool.",
    )
}
