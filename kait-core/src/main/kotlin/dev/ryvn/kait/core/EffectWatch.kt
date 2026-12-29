package dev.ryvn.kait.core

import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * What the writes made inside the block of a durable step, or inside the handler of a write tool, of run [runId] came
 * to; [enclosing] is the watch around it. Every write the runtime settles in these coroutines is seen here, whichever
 * agent, run or scope made it; a coroutine that does not inherit this context is not.
 */
internal class EffectWatch(
    private val runId: String,
    private val enclosing: EffectWatch?,
) : AbstractCoroutineContextElement(Key) {

    private val firstUnknown = AtomicReference<UnknownEffect?>(null)

    private val firstLanded = AtomicReference<String?>(null)

    /** The first write or durable step seen here, nested runs included, whose outcome is unknown. */
    val unknownWrite: UnknownEffect? get() = firstUnknown.get()

    /** The tool name of the first write seen here, nested runs and steps included, that completed. */
    val landedWrite: String? get() = firstLanded.get()

    /** Whether a write completed under a key made of another run's id, which a repeat would not send again. */
    @Volatile
    var newKeyWrite: Boolean = false
        private set

    /** Notes the completed write [toolName] and its [key], which its tool's key function made when it is [declared]. */
    fun noteLandedWrite(toolName: String, key: String, declared: Boolean) {
        firstLanded.compareAndSet(null, toolName)
        if (!declared && !key.startsWith("${OperationId.part(runId)}:")) newKeyWrite = true
        enclosing?.noteLandedWrite(toolName, key, declared)
    }

    /** Whether this is inside a write or durable step of run [run]. */
    fun isIn(run: String): Boolean = generateSequence(this) { it.enclosing }.any { it.runId == run }

    fun noteUnknown(unknown: UnknownEffect) {
        firstUnknown.compareAndSet(null, unknown)
        enclosing?.noteUnknown(unknown)
    }

    /**
     * Runs [block] under this watch, at once and in the caller's job: withContext would drop what [block] returned when
     * a cancellation came meanwhile, and the end of a write is not lost.
     */
    suspend fun <T> watching(block: suspend () -> T): T = suspendCoroutineUninterceptedOrReturn { caller ->
        block.startCoroutineUninterceptedOrReturn(Continuation(caller.context + this, caller::resumeWith))
    }

    companion object Key : CoroutineContext.Key<EffectWatch>
}

/** A write tool's call or a nested durable step ([what]) with an unknown outcome: its [name] and the [intentId] to ask by. */
internal class UnknownEffect(val what: String, val name: String, val intentId: String)
