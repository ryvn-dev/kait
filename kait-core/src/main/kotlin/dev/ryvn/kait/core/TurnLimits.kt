@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.ToolCall

/** What the limit [name] counts, as its name says without its number: `toolCalls` every call, `toolCalls:<tool>` those of one tool. */
private fun kindOf(name: String): String = name.substringBeforeLast('#')

private fun countsCall(name: String, tool: String): Boolean = kindOf(name).let { it == "toolCalls" || it == "toolCalls:$tool" }

/**
 * These counts of a turn of an earlier format, which counted the call at [at] of [tool] as used when it handed the call's
 * work to a child run: the call holds that instead, as its end is not known.
 */
internal fun Map<String, LimitCount>.withHeld(at: CallPosition, tool: String): Map<String, LimitCount> = mapValues { (name, count) ->
    if (count.used > 0 && countsCall(name, tool)) LimitCount(count.used - 1, count.held + (LimitCount.nameOf(at) to 1L)) else count
}

/**
 * What a turn counts toward the limits of its [middleware] in the counters of its [run], and how its saves keep that. The
 * save that enters a step holds each call of the step, so whoever reads the turn sees what may still run; the next save
 * after a call's end counts it as used when it reached its tool, and drops it when it was refused. How far a call came is
 * read from its step, never from what was held. A count [restored] under a name that no limit here has is kept: no call
 * is added to it, and what a call held of it is settled by how the call [ends]. One of a kind this version does not know
 * stays as it was read.
 */
internal class TurnLimits(
    middleware: List<AgentMiddleware<*>>,
    private val run: LoopRun?,
    private val restored: Map<String, LimitCount>,
    private val ends: RunCalls,
) {
    private val counters = middlewareLimits(middleware).mapNotNull { limit -> limit.counter?.let { limit.name to it } }.toMap()

    /** What a counter cannot hold of a count that is larger than it can go on from. */
    private fun beyondCounter(name: String): Long = (restored[name]?.used ?: 0).let { it - it.coerceAtMost(MAX_COUNTER) }

    /** Sets each counter to go on from what was used before the turn stopped. */
    fun restore() {
        for ((name, counter) in counters) run?.counter(counter)?.set((restored[name]?.used ?: 0).coerceAtMost(MAX_COUNTER).toInt())
    }

    /**
     * Counts the calls of the resumed step [at] that reached their tool after the turn's last save: those whose step in
     * [stored] says so, which are read back without the middleware, and the one that handed its work to a child run, which
     * goes through the middleware again and is not counted twice.
     */
    fun countReached(at: TurnCheckpoint.Tools, stored: StoredRun) {
        val run = run ?: return
        for ((index, call) in at.calls.withIndex()) {
            if (index in at.results) continue
            val position = CallPosition(at.progress.step, index)
            val linked = at.link?.index == index
            val record = stored.toolRecord(turnStep(position.step, index))
            if (!linked && record?.intent == null && record?.isReadCall != true) continue
            for ((name, counter) in counters) {
                if (!countsCall(name, call.name)) continue
                val amount = restored[name]?.held?.get(LimitCount.nameOf(position))?.coerceAtMost(MAX_COUNTER)?.toInt() ?: 1
                val passed = counter to operationIdFor(run.runId, position.step, index)
                run.counter(counter).addAndGet(amount)
                run.passes[passed] = amount
                if (linked) run.alreadyCounted += passed
            }
        }
    }

    /** The counts for a save of the turn, whose model step [step] made [calls] of which those in [answered] have a result. */
    fun counts(step: Int, calls: List<ToolCall> = emptyList(), answered: Set<Int> = emptySet()): Map<String, LimitCount> {
        val open = calls.indices.filter { it !in answered }.map { CallPosition(step, it) }
        val others = (restored - counters.keys).mapValues { (name, count) ->
            if (!kindOf(name).let { it == "toolCalls" || it.startsWith("toolCalls:") }) return@mapValues count
            val (held, ended) = count.held.entries.partition { LimitCount.positionOf(it.key) in open }
            val reached = ended.filter { ends[LimitCount.positionOf(it.key)]?.handler != HandlerEnd.NotCalled }
            LimitCount((count.used + reached.sumOf { it.value }).coerceAtMost(LimitCount.MAX_COUNT), held.associate { it.key to it.value })
        }
        return others + counters.mapValues { (name, counter) ->
            if (run == null) return@mapValues restored[name] ?: LimitCount(0)
            val passes = open.filter { countsCall(name, calls[it.index].name) }
                .associateWith { run.passes[counter to operationIdFor(run.runId, step, it.index)] ?: 0 }
            LimitCount(
                (beyondCounter(name) + run.counter(counter).get() - passes.values.sum()).coerceAtMost(LimitCount.MAX_COUNT),
                passes.entries.associate { (at, passed) -> LimitCount.nameOf(at) to maxOf(passed, 1).toLong() },
            )
        }
    }

    private companion object {
        /** The highest count a counter goes on from, which leaves it room to count. */
        const val MAX_COUNTER = Int.MAX_VALUE / 2L
    }
}
