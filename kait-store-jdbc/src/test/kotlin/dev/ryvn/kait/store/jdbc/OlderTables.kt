package dev.ryvn.kait.store.jdbc

/** The statements that take the tables under [prefix] back by hand from schema version [from] to [version]. */
internal fun takenBack(prefix: String, version: Int, from: Int = EXECUTION_SCHEMA_VERSION): List<String> = buildList {
    if (version <= 6 && from >= 7) {
        add("DROP INDEX ${prefix}steps_by_key")
        listOf("run_configs", "limit_totals").forEach { add("DROP TABLE $prefix$it") }
        val added = mapOf(
            "runs" to listOf("stop_request", "stop_seen"),
            "steps" to listOf("tool", "idempotency_key", "outcome", "output"),
            "approvals" to listOf("note"),
            "run_record_heads" to listOf("format", "move_table"),
        )
        for ((table, columns) in added) columns.forEach { add("ALTER TABLE $prefix$table DROP COLUMN $it") }
        add("DELETE FROM ${prefix}schema WHERE name = 'execution_reads'")
    }
    if (version <= 5) listOf("heads", "events", "aliases").forEach { add("DROP TABLE ${prefix}run_record_$it") }
    if (version <= 4) {
        add("DROP TABLE ${prefix}run_leases")
        add("ALTER TABLE ${prefix}steps DROP COLUMN start_epoch")
    }
    if (version <= 3) {
        listOf("reference", "expiry").forEach { add("DROP INDEX ${prefix}approvals_by_$it") }
        listOf("reference", "edited_arguments", "tenant", "principal", "expires_at").forEach {
            add("ALTER TABLE ${prefix}approvals DROP COLUMN $it")
        }
    }
    add("UPDATE ${prefix}schema SET version = $version WHERE name = 'execution'")
}
