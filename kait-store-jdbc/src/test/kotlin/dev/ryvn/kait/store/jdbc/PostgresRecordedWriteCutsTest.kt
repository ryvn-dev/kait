@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.released.Database
import javax.sql.DataSource

class PostgresRecordedWriteCutsTest : JdbcRecordedWriteCutsTest() {
    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_c") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL recorded write cut tests")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.dropTables(
            *Database.storeTables.map { tablePrefix + it }.toTypedArray(),
            conversationTable,
            conversationTable + "_hwm",
            conversationTable + "_schema",
        )
    }
}
