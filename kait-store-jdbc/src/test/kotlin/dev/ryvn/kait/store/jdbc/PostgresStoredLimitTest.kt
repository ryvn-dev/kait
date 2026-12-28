@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap

class PostgresStoredLimitTest : JdbcStoredLimitTest() {
    private val name = PostgresTestDatabase.uniqueName("kait_l")
    private val prefixes = ConcurrentHashMap.newKeySet<String>()

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL stored limit tests")
    }

    override fun store(tables: String, clock: Clock?): JdbcExecutionStore {
        val prefix = "${name}_${tables}_".also { prefixes += it }
        return JdbcExecutionStore(PostgresTestDatabase.dataSource(), JdbcDialect.PostgreSql, prefix, clock)
    }

    override fun disposeStorage() {
        if (prefixes.isNotEmpty()) {
            PostgresTestDatabase.dropTables(*prefixes.flatMap { prefix -> Database.storeTables.map { prefix + it } }.toTypedArray())
        }
    }
}
