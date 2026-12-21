@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.junit.jupiter.api.Test
import javax.sql.DataSource
import kotlin.test.assertEquals

/** The conversation store contract on PostgreSQL with every session at [isolation]. */
abstract class PostgresConversationStoreContract(private val isolation: String) : JdbcConversationStoreContract() {

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tableName: String = PostgresTestDatabase.uniqueName("kait_conversations_")

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL conversation store contract at $isolation")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource(isolation)

    override fun disposeStore() {
        PostgresTestDatabase.dropTables(tableName, "${tableName}_hwm", "${tableName}_schema")
    }

    @Test
    fun `every connection of this contract runs at the isolation level under test`() {
        PostgresTestDatabase.assumeAvailable("the isolation check")
        assertEquals(isolation, PostgresTestDatabase.sessionIsolation(newDataSource()))
    }
}

class PostgresConversationStoreContractTest : PostgresConversationStoreContract("read committed")

class PostgresRepeatableReadConversationStoreContractTest : PostgresConversationStoreContract("repeatable read")

class PostgresSerializableConversationStoreContractTest : PostgresConversationStoreContract("serializable")
