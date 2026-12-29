package dev.ryvn.kait.tools.files

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** Says to the code of one call that its time is over; the code asks between two steps of its work. */
internal class Stop {
    @Volatile
    private var told = false

    fun tell() {
        told = true
    }

    fun check() {
        if (told) throw Told()
    }

    private class Told : RuntimeException("The call is over.", null, false, false)
}

private const val CALLS_AT_ONCE = 16

/** Threads of their own, so that a call which a disk holds up never keeps one the application needs. */
private val readers = Dispatchers.IO.limitedParallelism(CALLS_AT_ONCE, "kait-files")

/**
 * What the blocking [block] returns, or null once [limit] has passed, whatever [block] does then: it is told to stop and
 * left behind, which is safe because it only reads. The clock is a real one, so a test's virtual time cannot make it early.
 */
internal suspend fun <T : Any> within(limit: Duration, block: (Stop) -> T): T? = withContext(Dispatchers.Default) {
    val stop = Stop()
    val work = CoroutineScope(readers).async { block(stop) }
    try {
        withTimeoutOrNull(limit) { work.await() }
    } finally {
        stop.tell()
        work.cancel()
    }
}
