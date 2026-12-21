@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * The tool calls of one model step outside a turn, in call order: a run of reads, or of writes declared parallel, runs
 * side by side, at most [maxParallelTools] at once with their events sent one at a time; every other call runs alone.
 */
internal class ToolBatch<C>(
    private val pipeline: ToolPipeline<C>,
    private val toolsByName: Map<String, Tool>,
    private val maxParallelTools: Int,
    private val failures: ToolFailureMode,
) {
    suspend fun executeTools(
        calls: List<ToolCall>,
        context: C,
        emit: (suspend (AgentEvent) -> Unit)?,
        visibleTools: Set<String>? = null,
        step: Int = 0,
    ): List<ToolResult> {
        val runId = currentCoroutineContext()[KaitRun]?.runId ?: ""
        fun operationId(index: Int): String = operationIdFor(runId, step, index)
        if (calls.size == 1) {
            return listOf(
                pipeline.execute(ToolInvocation.loop(calls.single(), context, operationId(0), failures, visibleTools, emit)),
            )
        }
        val emitMutex = Mutex()
        val guardedEmit: (suspend (AgentEvent) -> Unit)? = emit?.let { target ->
            { event: AgentEvent -> emitMutex.withLock { target(event) } }
        }
        val semaphore = Semaphore(maxParallelTools)
        val results = ArrayList<ToolResult>(calls.size)
        var index = 0
        while (index < calls.size) {
            val kind = groupKind(calls[index])
            var end = index + 1
            if (kind != 0) {
                while (end < calls.size) {
                    if (groupKind(calls[end]) != kind) break
                    end++
                }
            }
            val group = calls.subList(index, end)
            results += if (group.size == 1) {
                listOf(
                    pipeline.execute(ToolInvocation.loop(group.single(), context, operationId(index), failures, visibleTools, guardedEmit)),
                )
            } else {
                coroutineScope {
                    group.mapIndexed { offset, call ->
                        async {
                            semaphore.withPermit {
                                pipeline.execute(
                                    ToolInvocation.loop(call, context, operationId(index + offset), failures, visibleTools, guardedEmit),
                                )
                            }
                        }
                    }.awaitAll()
                }
            }
            index = end
        }
        return results
    }

    /** 1 for a read, 2 for a write declared parallel, 0 for any other call, which runs alone. */
    private fun groupKind(call: ToolCall): Int {
        val tool = toolsByName[call.name]
        return when {
            tool == null -> 0
            !tool.writes -> 1
            tool.parallel -> 2
            else -> 0
        }
    }
}
