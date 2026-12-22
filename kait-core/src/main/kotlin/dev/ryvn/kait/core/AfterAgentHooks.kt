@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.CleanupTimeoutException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunEnd
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * Runs every afterAgent hook in reverse registration order, under NonCancellable and bounded by cleanupTimeout, as
 * a run ends. A hook sees [end], or the failure of a hook that ran before it; [adopt] gets a replacement only when
 * that is [RunEnd.Completed]. Returns the hooks' failure, the later ones suppressed into the first.
 */
internal suspend fun <C> afterAgentHooks(
    middleware: List<AgentMiddleware<C>>,
    cleanupTimeout: Duration?,
    end: RunEnd,
    context: C,
    snapshot: () -> AgentState,
    adopt: (AgentState, AgentState) -> Unit,
): Throwable? {
    var afterFailure: Throwable? = null
    withContext(NonCancellable) {
        val cleanup: suspend () -> Unit = {
            for (mw in middleware.asReversed()) {
                try {
                    val before = snapshot()
                    val hookEnd = afterFailure?.let { RunEnd.Failed(it) } ?: end
                    val replacement = mw.afterAgent(before, hookEnd, context)
                    if (hookEnd is RunEnd.Completed) adopt(replacement, before)
                } catch (e: TimeoutCancellationException) {
                    if (!currentCoroutineContext().isActive) throw e
                    val hookFailure = IllegalStateException(
                        "afterAgent hook timed out or was cancelled: ${e.message}. " +
                            "Bound cleanup with cleanupTimeout instead of " +
                            "withTimeout inside the hook.",
                        e,
                    )
                    val existing = afterFailure
                    if (existing == null) {
                        afterFailure = hookFailure
                    } else {
                        existing.addSuppressed(hookFailure)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    val existing = afterFailure
                    if (existing == null) {
                        afterFailure = e
                    } else {
                        existing.addSuppressed(e)
                    }
                }
            }
        }
        if (cleanupTimeout == null) {
            cleanup()
        } else if (withTimeoutOrNull(cleanupTimeout) { cleanup() } == null) {
            val timeoutFailure = CleanupTimeoutException(cleanupTimeout)
            val existing = afterFailure
            if (existing == null) {
                afterFailure = timeoutFailure
            } else {
                existing.addSuppressed(timeoutFailure)
            }
        }
    }
    return afterFailure
}
