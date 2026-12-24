@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import javax.sql.DataSource

class PostgresToolCallTimeoutTest : JdbcToolCallTimeoutTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_w") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL tool call timeout tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
        )
    }
}
