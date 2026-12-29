@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore

class PostgresRepeatAfterUnknownTest : JdbcRepeatAfterUnknownTest() {
    private val prefix = PostgresTestDatabase.uniqueName("kait_ru") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL repeat tests")
    }

    override fun store(): JdbcExecutionStore = JdbcExecutionStore(PostgresTestDatabase.dataSource(), JdbcDialect.PostgreSql, prefix)

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(*Database.storeTables.map { prefix + it }.toTypedArray())
    }
}
