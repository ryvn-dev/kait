@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.Description
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolContent
import dev.ryvn.kait.ToolsBuilder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.Serializable

/** The arguments of [READ_TOOL_OUTPUT], which the sentence at the end of a cut output gives. */
@Serializable
internal class ReadOn(
    @Description("The output to read, as the cut output names it") val output: String,
    @Description("The character to read from, as the cut output gives it") val from: Int = 0,
)

/**
 * The tool a run offers its model once it cut an output: it reads on in the outputs of that run and no other, at most
 * [limit] characters at a time. What it cannot read it says in words, so that a wrong guess of the model ends no run.
 */
internal fun toolOutputReader(limit: Int): Tool = ToolsBuilder<Any?>().apply {
    readTool<ReadOn, ToolContent>(
        READ_TOOL_OUTPUT,
        "Reads on in an output of this turn that was cut. Pass output and from as the sentence at its end gives them.",
    ) { asked ->
        val run = currentCoroutineContext()[KaitRun] as? LoopRun
            ?: throw IllegalStateException("Only the model's own calls in a run read a cut output.")
        run.pageOf(asked.output, asked.from, limit)
    }
}.build().single()

private suspend fun LoopRun.pageOf(output: String, from: Int, limit: Int): ToolContent {
    val ended = calls.settled()
    val call = ended.firstOrNull { it.outputId == output }
        ?: return ToolContent(
            "Nothing was read: this turn has no cut output '$output'. Call $READ_TOOL_OUTPUT again with output set to one of: " +
                "${ended.filter { it.end?.full != null }.joinToString { it.outputId }}.",
        )
    val full = call.end?.full
    val text = full?.let { it.text ?: keptOutput?.invoke(turnStep(call.at.step, call.at.index)) }
        ?: return ToolContent(
            "No more of output '$output' is kept: it was sent whole, or its rest is gone. For more, call '${call.tool}' " +
                "again with a narrower request.",
        )
    if (from !in text.indices) {
        return ToolContent(
            "Output '$output' has ${text.length} characters, so there is nothing at $from. Pass a from between 0 and " +
                "${text.length - 1}.",
        )
    }
    val end = text.pageEnd(from, limit)
    val page = ToolContent(text.substring(from, end))
    return when {
        end < text.length -> page.withNext(nextPage(output, end))
        text.length < full.length -> page.withText(
            "${page.text}\n\n[Cut: the tool returned ${full.length} characters and only the first ${text.length} are kept. " +
                "For the rest, call '${call.tool}' again with a narrower request.]",
        )
        else -> page
    }
}

/**
 * The whole text of the cut output that [step] keeps, or null when there is none. A store that wraps another and does not
 * forward the call, as one compiled against an earlier version cannot, costs the model this text and not the run.
 */
internal suspend fun DurableRunState.keptOutput(step: StepKey): String? = try {
    store.stepOutput(runId, step)
} catch (unread: KaitConfigurationException) {
    if (unread.code != "KAIT-E251") throw unread
    logOutputNotRead(runId, unread)
    null
}

private val SettledCall.outputId: String get() = turnStepId(at.step, at.index)

/** Where the page of this text that starts at [from] ends: after [limit] characters, never in the middle of one, and never at [from]. */
private fun String.pageEnd(from: Int, limit: Int): Int {
    val end = minOf(from + limit, length)
    return when {
        end == length || !this[end - 1].isHighSurrogate() -> end
        end - 1 > from -> end - 1
        else -> end + 1
    }
}
