@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import javax.sql.DataSource

class PostgresConversationVersionsTest : JdbcConversationVersionsTest() {
    private val schema: String = PostgresTestDatabase.uniqueName("kait_versions_")

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tableName: String = "$schema.kait_conversations"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL conversation version tests")
        PostgresTestDatabase.execute("CREATE SCHEMA $schema")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource()

    override fun disposeStorage() {
        PostgresTestDatabase.execute("DROP SCHEMA IF EXISTS $schema CASCADE")
    }
}
