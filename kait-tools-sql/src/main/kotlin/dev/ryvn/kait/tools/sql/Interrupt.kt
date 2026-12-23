package dev.ryvn.kait.tools.sql

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.sql.SQLException
import java.sql.Statement
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Stops what runs on a statement's connection from another thread, and never once that connection may be closing. */
internal class Interrupt {
    private var statement: Statement? = null

    /** Why the work was stopped; null while it was not. */
    @Volatile
    var reason: Reason? = null
        private set

    enum class Reason { TimeLimit, Cancelled }

    fun <T> reaching(statement: Statement, block: () -> T): T {
        synchronized(this) { this.statement = statement }
        try {
            return block()
        } finally {
            synchronized(this) { this.statement = null }
        }
    }

    fun fire(reason: Reason) {
        this.reason = reason
        synchronized(this) {
            try {
                statement?.cancel()
            } catch (_: SQLException) {
                // The next round tries again.
            }
        }
    }
}

private val INTERRUPT_EVERY = 20.milliseconds

/**
 * Runs the blocking [block] on `Dispatchers.IO` and interrupts it after [limit], or when the caller is cancelled. An
 * interrupt that lands between two statements is lost, so it is sent until [block] has ended. The clock is a real one
 * on another dispatcher: 64 stuck queries cannot keep it from running, nor a test's virtual time make it early.
 * `Statement.setQueryTimeout` is no help: in the SQLite driver it only sets how long a statement waits for a lock.
 */
internal suspend fun <T> interruptible(limit: Duration, block: (Interrupt) -> T): T = withContext(Dispatchers.IO) {
    val interrupt = Interrupt()
    val work = async { block(interrupt) }
    val watchdog = launch(Dispatchers.Default) {
        var reason = Interrupt.Reason.Cancelled
        try {
            delay(limit)
            reason = Interrupt.Reason.TimeLimit
        } finally {
            withContext(NonCancellable) {
                while (!work.isCompleted) {
                    interrupt.fire(reason)
                    delay(INTERRUPT_EVERY)
                }
            }
        }
    }
    try {
        work.await()
    } finally {
        watchdog.cancel()
    }
}
