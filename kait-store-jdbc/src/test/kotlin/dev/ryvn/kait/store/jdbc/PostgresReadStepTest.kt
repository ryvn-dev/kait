@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import javax.sql.DataSource

class PostgresReadStepTest : JdbcReadStepTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_rs") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL read step tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *listOf("runs", "steps", "approvals", "schema", "run_leases", "run_record_heads", "run_record_events", "run_record_aliases").map { tablePrefix + it }.toTypedArray(),
        )
    }
}
