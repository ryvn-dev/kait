package dev.ryvn.kait.test

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import java.util.Timer
import java.util.TimerTask
import kotlin.concurrent.schedule
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One call to a process that may stop while the call waits. Its code runs on the thread of the search. When the process stops
 * on another thread, such as that of a server, nobody answers any more, and a client in the call would wait until its own
 * time limit. So a second after such a stop the wait is ended: the thread is interrupted while it is in the code of the call,
 * and [job], which is that of a call that suspends, is cancelled.
 */
internal class StoppedCall(private val job: Job) {
    private val lock = Any()
    private val thread = Thread.currentThread()
    private var inside = false
    private var over = false
    private var interrupted = false
    private var task: TimerTask? = null
    private var stopped: TimeSource.Monotonic.ValueTimeMark? = null

    /** The thread on which the process stopped, when that is not the one of the call. */
    @Volatile
    var elsewhere: String? = null
        private set

    /** Whether the wait was ended from here. */
    @Volatile
    var ended = false
        private set

    /** Whether the call still went on [GRACE] after its wait was ended, so that ending it did not help. */
    @Volatile
    var wentOn = false
        private set

    /** How long the call went on after the process had stopped on another thread; known once it is over. */
    @Volatile
    var waited: Duration = Duration.ZERO
        private set

    suspend fun make(block: suspend () -> Any?): Any? = suspendCoroutineUninterceptedOrReturn { continuation ->
        synchronized(lock) { inside = true }
        try {
            block.startCoroutineUninterceptedOrReturn(continuation)
        } finally {
            synchronized(lock) {
                inside = false
                if (interrupted) Thread.interrupted()
            }
        }
    }

    /** The process stops now, on the thread that calls this. */
    fun processStopped() {
        val here = Thread.currentThread()
        if (here === thread) return
        synchronized(lock) {
            if (over || stopped != null) return
            stopped = TimeSource.Monotonic.markNow()
            elsewhere = here.name
            task = timer.schedule(GRACE.inWholeMilliseconds) { endWait() }
        }
    }

    /** The call ended; nothing is interrupted from here on. */
    fun over(): Unit = synchronized(lock) {
        over = true
        waited = stopped?.elapsedNow() ?: Duration.ZERO
        task?.cancel()
    }

    private fun endWait() {
        synchronized(lock) {
            if (over) return
            ended = true
            if (inside) {
                interrupted = true
                thread.interrupt()
            }
            task = timer.schedule(GRACE.inWholeMilliseconds) { synchronized(lock) { wentOn = !over } }
        }
        job.cancel(CancellationException("The process stopped, and nobody answers this call any more."))
    }

    companion object {
        /** How long an exception of the stopped process may take to reach the caller by itself. */
        private val GRACE = 1.seconds

        private val timer by lazy { Timer("kait-test: calls to a stopped process", true) }
    }
}
