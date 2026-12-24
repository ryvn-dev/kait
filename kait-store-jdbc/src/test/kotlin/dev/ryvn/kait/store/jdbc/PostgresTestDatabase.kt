package dev.ryvn.kait.store.jdbc

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import javax.sql.DataSource

/** The PostgreSQL database named by KAIT_TEST_POSTGRES_URL; tests that need it are skipped when it is not set. */
internal object PostgresTestDatabase {
    const val URL_VARIABLE: String = "KAIT_TEST_POSTGRES_URL"

    val databaseUrl: String? = System.getenv(URL_VARIABLE)?.takeIf { it.isNotBlank() }

    fun assumeAvailable(what: String) {
        assumeTrue(databaseUrl != null, "$URL_VARIABLE is not set, so $what was not run.")
    }

    /** A new data source; with [isolation] every session starts at that level, as a pool configured for it would. */
    fun dataSource(isolation: String? = null): DataSource = PGSimpleDataSource().apply {
        setURL(databaseUrl)
        if (isolation != null) options = "-c default_transaction_isolation=" + isolation.replace(" ", "\\ ")
    }

    fun uniqueName(stem: String): String = stem + UUID.randomUUID().toString().replace("-", "").take(12)

    fun dropTables(vararg tables: String) {
        if (databaseUrl == null) return
        dataSource().connection.use { connection ->
            connection.createStatement().use { statement -> tables.forEach { statement.execute("DROP TABLE IF EXISTS $it") } }
        }
    }

    /**
     * Drops every table whose name starts with [prefix], read from the catalog, so a table that a later format adds is
     * dropped too and no list in a test has to follow the schema.
     */
    fun dropTablesOf(prefix: String) {
        if (databaseUrl == null) return
        require(prefix.length >= 8) { "The prefix '$prefix' is too short to be one test's own." }
        dataSource().connection.use { connection ->
            val tables = connection.prepareStatement(
                "SELECT quote_ident(schemaname) || '.' || quote_ident(tablename) FROM pg_tables " +
                    "WHERE schemaname = current_schema() AND left(tablename, ?) = ?",
            ).use { statement ->
                statement.setInt(1, prefix.length)
                statement.setString(2, prefix)
                statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
            }
            connection.createStatement().use { statement -> tables.forEach { statement.execute("DROP TABLE IF EXISTS $it CASCADE") } }
        }
    }

    fun execute(sql: String) {
        if (databaseUrl == null) return
        dataSource().connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    fun sessionIsolation(source: DataSource): String =
        source.connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SHOW transaction_isolation").use { row ->
                    row.next()
                    row.getString(1)
                }
            }
        }
}
