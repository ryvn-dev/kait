package dev.ryvn.kait.test

/**
 * The connections that the processes of one history opened. A framework may define something on each connection that it opens, such
 * as with `CREATE EXTENSION IF NOT EXISTS vector`, before the service gets it. That is the set-up of a connection and no work of a
 * call. [work] has the definitions that are known to be none, see [ofService].
 */
internal class OpenedConnections(private val work: Set<String>) {
    private val all = mutableListOf<Opened>()
    private val setUps = mutableSetOf<String>()

    /** Notes a new connection to [database], which is equal for all connections to the same one. */
    fun open(database: Any): Opened = synchronized(all) { Opened(database).also { all += it } }

    /** The definitions that some connection did not begin with, unless one was taken for a set-up before that. */
    fun ofService(): Set<String> = synchronized(all) {
        all.flatMap { one -> one.defined.filter { text -> all.any { it.ran && it.database == one.database && text !in it.defined } } }.toSet() - setUps
    }

    /** A connection, and what it committed first, for as long as that only defined something. */
    inner class Opened(val database: Any) {
        val defined = mutableListOf<String>()
        var ran = false
            private set
        private var changed = false

        /** Notes that a statement runs. */
        fun runs(): Unit = synchronized(all) { ran = true }

        /**
         * Whether [commit], which comes next, is the set-up of this connection: it only defines something, no row was changed here before
         * it, and every other connection to the database on which a statement ran has begun with the same text. So the first connection
         * of a history is never known for it, unless `kept` had one.
         */
        fun setsUpWith(commit: SqlWork): Boolean = synchronized(all) {
            val definition = commit.definition
            if (definition == null && commit.changes.isNotEmpty()) changed = true
            if (changed || definition == null || definition in work) return false
            val others = all.filter { it !== this && it.ran && it.database == database }
            (others.isNotEmpty() && others.all { it.defined.getOrNull(defined.size) == definition }).also { if (it) setUps += definition }
        }

        /** Notes that the database carried [commit] out. */
        fun carriedOut(commit: SqlWork): Unit = synchronized(all) {
            if (!changed) commit.definition?.let { defined += it }
        }
    }
}
