@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Worker
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** A [Worker] process of this build that can also be stopped, and killed, at every transaction [storeWrites] names. */
internal object KillableWorker {
    @JvmStatic
    fun main(args: Array<String>) = Worker.serve(args) { source, stops -> storeWrites(source, stops::pass) }
}

/**
 * [source], telling [reached] of every transaction that stores something: "before 3 StepEnd" when it is about to commit
 * and "3 StepEnd" once it did. They count from 1 and are named as `StorePoint` names a store's changes; one that only
 * grants, renews or gives back a lease is passed over, because when it comes depends on the time.
 */
internal fun storeWrites(source: DataSource, reached: (String) -> Unit): DataSource {
    val writes = ConcurrentHashMap<Connection, MutableList<String>>()
    val named = ConcurrentHashMap<Connection, String>()
    val count = AtomicInteger()
    val watched = WatchedDataSource(source)
    watched.before = { connection, sql ->
        if (sql == WatchedDataSource.COMMIT) {
            storedBy(writes.remove(connection).orEmpty())?.let { change ->
                named[connection] = "${count.incrementAndGet()} $change"
                reached("before ${named[connection]}")
            }
        }
    }
    watched.after = { connection, sql ->
        when (sql) {
            WatchedDataSource.COMMIT -> named.remove(connection)?.let(reached)
            WatchedDataSource.CLOSE -> writes.remove(connection)
            else -> if (!sql.startsWith("SELECT")) writes.getOrPut(connection, ::mutableListOf) += sql
        }
    }
    return watched.dataSource
}

private fun storedBy(statements: List<String>): String? {
    fun any(verb: String, table: String) = statements.any { Regex("$verb \\w*$table\\b").containsMatchIn(it) }
    return when {
        any("INSERT INTO", "_steps") -> "StepStart"
        any("UPDATE", "_steps") -> "StepEnd"
        any("INSERT INTO", "_approvals") -> "ApprovalRequest"
        any("UPDATE", "_approvals") -> "ApprovalDecision"
        any("(INSERT INTO|UPDATE)", "_runs") -> "RunSave"
        any("(INSERT INTO|UPDATE)", "_conversations") -> "Conversation"
        any("INSERT INTO", "_run_record_events") -> "RunEvent"
        else -> null
    }
}
