package dev.ryvn.kait.core

import dev.ryvn.kait.KaitRun
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/**
 * The context a model or tool call [entered] its middleware with. A middleware may call its handler from a scope of its
 * own, which holds nothing of the run, or what it holds of the run it was made in: [run] gives the handler what Kait
 * keeps in [entered] then, so budgets, limits, lease checks and records hold there too.
 */
internal class CallContext(private val entered: CoroutineContext) {
    /** Runs [block] in the caller's context, with Kait's own elements replaced by those of [entered] when the call left its run. */
    suspend fun <T> run(block: suspend () -> T): T {
        val here = currentCoroutineContext()
        if (perCall.all { here[it] === entered[it] }) return block()
        // The scope keeps its job, its dispatcher and what else is its own. withContext could add to it, not take away.
        val restored = here.fold(entered.minusKey(Job).minusKey(ContinuationInterceptor)) { kept, element ->
            if (ofKait(element)) kept else kept + element
        }
        return suspendCoroutine { caller -> block.startCoroutine(Continuation(restored, caller::resumeWith)) }
    }

    private companion object {
        /** What the run or this one call of it put there, and no middleware may replace. */
        val perCall: List<CoroutineContext.Key<*>> = listOf(KaitRun, StreamEmission, ModelCallTrace)

        val kait: String = KaitRun::class.java.packageName + "."

        fun ofKait(element: CoroutineContext.Element): Boolean = element.javaClass.name.startsWith(kait)
    }
}
