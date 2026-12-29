@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore

class PostgresChildAgentTakeoverTest : JdbcChildAgentTakeoverTest() {
    private val prefix = PostgresTestDatabase.uniqueName("kait_takeover") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL tests of a delegation taken over")
    }

    override fun process(): JdbcExecutionStore = JdbcExecutionStore(PostgresTestDatabase.dataSource(), JdbcDialect.PostgreSql, prefix)

    override fun conversations(): JdbcConversationStore =
        JdbcConversationStore(PostgresTestDatabase.dataSource(), JdbcDialect.PostgreSql, "${prefix}conversations")

    override fun disposeStorage() {
        PostgresTestDatabase.dropTablesOf(prefix)
    }
}
