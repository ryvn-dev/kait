@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.junit.jupiter.api.Test
import javax.sql.DataSource
import kotlin.test.assertEquals

/** The execution store contract on PostgreSQL with every session at [isolation]. */
abstract class PostgresExecutionStoreContract(private val isolation: String) : JdbcExecutionStoreContract() {

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = PostgresTestDatabase.uniqueName("kait_x") + "_"

    override fun prepareStorage() {
        PostgresTestDatabase.assumeAvailable("the PostgreSQL execution store contract at $isolation")
    }

    override fun newDataSource(): DataSource = PostgresTestDatabase.dataSource(isolation)

    override fun disposeStore() {
        PostgresTestDatabase.dropTables(*listOf("runs", "steps", "approvals", "schema", "run_leases", "run_record_heads", "run_record_events", "run_record_aliases", "files", "file_chunks").map { tablePrefix + it }.toTypedArray())
    }

    @Test
    fun `every connection of this contract runs at the isolation level under test`() {
        assertEquals(isolation, PostgresTestDatabase.sessionIsolation(newDataSource()))
    }
}

class PostgresExecutionStoreContractTest : PostgresExecutionStoreContract("read committed")

class PostgresRepeatableReadExecutionStoreContractTest : PostgresExecutionStoreContract("repeatable read")

class PostgresSerializableExecutionStoreContractTest : PostgresExecutionStoreContract("serializable")
