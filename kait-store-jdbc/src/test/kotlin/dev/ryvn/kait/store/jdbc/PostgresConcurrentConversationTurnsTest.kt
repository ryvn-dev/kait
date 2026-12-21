@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import javax.sql.DataSource

class PostgresConcurrentConversationTurnsTest : ConcurrentConversationTurns() {
    private val databaseUrl: String? = System.getenv(URL_VARIABLE)

    override val dialect: JdbcDialect = JdbcDialect.PostgreSql

    override val tableName: String = "kait_turns_" + UUID.randomUUID().toString().replace("-", "").take(16)

    override fun prepareStorage() {
        assumeTrue(!databaseUrl.isNullOrBlank(), "$URL_VARIABLE is not set, so the PostgreSQL concurrent turn test was not run.")
    }

    override fun newDataSource(): DataSource = PGSimpleDataSource().apply { setURL(databaseUrl) }

    override fun disposeStorage() {
        if (databaseUrl.isNullOrBlank()) return
        newDataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                listOf(tableName, "${tableName}_hwm", "${tableName}_schema").forEach { statement.execute("DROP TABLE IF EXISTS $it") }
            }
        }
    }

    private companion object {
        const val URL_VARIABLE = "KAIT_TEST_POSTGRES_URL"
    }
}
