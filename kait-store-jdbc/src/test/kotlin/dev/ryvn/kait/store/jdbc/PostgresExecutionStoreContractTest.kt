@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import javax.sql.DataSource

class PostgresExecutionStoreContractTest : JdbcExecutionStoreContract() {
    private val databaseUrl: String? = System.getenv(URL_VARIABLE)

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tablePrefix: String = "kait_x" + UUID.randomUUID().toString().replace("-", "").take(12) + "_"

    override fun prepareStorage() {
        assumeTrue(!databaseUrl.isNullOrBlank(), "$URL_VARIABLE is not set, so the PostgreSQL execution store contract was not run.")
    }

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun disposeStore() {
        if (databaseUrl.isNullOrBlank()) return
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                listOf("runs", "steps", "approvals").forEach { statement.execute("DROP TABLE IF EXISTS $tablePrefix$it") }
            }
        }
    }

    private companion object {
        const val URL_VARIABLE = "KAIT_TEST_POSTGRES_URL"
    }
}
