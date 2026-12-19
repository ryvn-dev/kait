@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID

class PostgresConversationStoreContractTest : ConversationStoreContract() {
    private val tableName = "kait_conversations_" + UUID.randomUUID().toString().replace("-", "").take(16)
    private var dataSource: PGSimpleDataSource? = null

    override fun createStore(): ConversationStore {
        val url = System.getenv(URL_VARIABLE)
        assumeTrue(!url.isNullOrBlank(), "$URL_VARIABLE is not set, so the PostgreSQL store contract was not run.")
        val source = PGSimpleDataSource().apply { setURL(url) }
        dataSource = source
        val store = JdbcConversationStore(source, JdbcDialect.PostgreSql, tableName)
        runBlocking { store.createSchema() }
        return store
    }

    override fun disposeStore() {
        val source = dataSource ?: return
        source.connection.use { connection ->
            connection.createStatement().use { it.execute("DROP TABLE IF EXISTS $tableName") }
        }
    }

    private companion object {
        const val URL_VARIABLE = "KAIT_TEST_POSTGRES_URL"
    }
}
