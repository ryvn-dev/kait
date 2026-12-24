@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.rag.langchain4j

import dev.langchain4j.data.embedding.Embedding
import dev.langchain4j.data.segment.TextSegment
import dev.langchain4j.model.embedding.EmbeddingModel
import dev.langchain4j.model.output.Response
import dev.langchain4j.store.embedding.pgvector.DefaultMetadataStorageConfig
import dev.langchain4j.store.embedding.pgvector.MetadataStorageConfig
import dev.langchain4j.store.embedding.pgvector.MetadataStorageMode
import dev.langchain4j.store.embedding.pgvector.PgVectorEmbeddingStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.rag.DocumentPart
import dev.ryvn.kait.rag.SearchScope
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.postgresql.ds.PGSimpleDataSource
import java.util.Random
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.sql.DataSource

/**
 * Gives each word a direction of its own and a text the sum of its words: texts that share words are close, and two
 * texts with different words never have the same vector, as with a real model. [WordModel] gives thousands of passages
 * one vector, which an approximate index treats as one entry.
 */
internal class SpreadModel : EmbeddingModel {
    override fun embedAll(segments: List<TextSegment>): Response<List<Embedding>> =
        Response.from(segments.map { vectorOf(it.text()) })

    override fun dimension(): Int = DIMENSION

    private fun vectorOf(text: String): Embedding {
        val vector = FloatArray(DIMENSION)
        vector[0] = 0.1f
        Regex("\\p{L}+").findAll(text.lowercase()).forEach { word ->
            val direction = Random(word.value.hashCode().toLong())
            for (i in vector.indices) vector[i] += direction.nextGaussian().toFloat()
        }
        return Embedding.from(vector)
    }

    companion object {
        const val DIMENSION: Int = 64
    }
}

/** How the vectors of a table are searched: with no index of their own, which is exact, or with an approximate one. */
internal enum class VectorIndex { None, Hnsw, IvfFlat }

/**
 * The PostgreSQL database with the `vector` extension that KAIT_TEST_PGVECTOR_URL names; the tests that need it are
 * skipped when it is not set. KAIT_TEST_PGVECTOR_INDEX is `none` (the default), `hnsw` or `ivfflat`,
 * KAIT_TEST_PGVECTOR_SETTINGS holds settings for every session, as in `enable_seqscan=off,hnsw.iterative_scan=off`, and
 * KAIT_TEST_PGVECTOR_BULK is the number of passages of the large tenant, 5000 when it is not set.
 *
 * Every table holds a large tenant, `bulk`, beside what a test stores: [BULK] passages, of which [NEAR] are closer to
 * the query of the tests than anything a test stores. An approximate index is made once they are in the table. The plan
 * PostgreSQL chooses for a search with a scope is printed once for each table: a run says nothing about an index that
 * the planner did not use.
 */
internal object PgVectorDatabase {
    const val URL_VARIABLE: String = "KAIT_TEST_PGVECTOR_URL"
    const val INDEX_VARIABLE: String = "KAIT_TEST_PGVECTOR_INDEX"
    const val SETTINGS_VARIABLE: String = "KAIT_TEST_PGVECTOR_SETTINGS"
    const val BULK_VARIABLE: String = "KAIT_TEST_PGVECTOR_BULK"
    const val LISTS: Int = 10

    val BULK: Int = System.getenv(BULK_VARIABLE)?.trim()?.takeIf { it.isNotEmpty() }?.toInt() ?: 5_000
    val NEAR: Int = BULK * 2 / 5

    val bulk: SearchScope = SearchScope("tenant" to "bulk")

    private val databaseUrl: String? = System.getenv(URL_VARIABLE)?.takeIf { it.isNotBlank() }

    val index: VectorIndex = when (val named = System.getenv(INDEX_VARIABLE)?.trim()?.lowercase().orEmpty()) {
        "", "none" -> VectorIndex.None
        "hnsw" -> VectorIndex.Hnsw
        "ivfflat" -> VectorIndex.IvfFlat
        else -> error("$INDEX_VARIABLE is '$named'; use none, hnsw or ivfflat.")
    }

    /** True when a search of this run compares the query with every passage. */
    val exact: Boolean = index == VectorIndex.None

    private val settings: List<String> = System.getenv(SETTINGS_VARIABLE).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private val bulkTables = ConcurrentHashMap<MetadataStorageMode, String>()
    private val made = ConcurrentHashMap.newKeySet<String>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread { runCatching { for (table in made.toList()) execute("DROP TABLE IF EXISTS $table") } })
    }

    fun assumeAvailable() {
        assumeTrue(databaseUrl != null, "$URL_VARIABLE is not set, so the tests on a PostgreSQL database with pgvector were not run.")
    }

    private fun dataSource(): DataSource = PGSimpleDataSource().apply {
        setURL(databaseUrl)
        if (settings.isNotEmpty()) options = settings.joinToString(" ") { "-c $it" }
    }

    fun execute(sql: String) {
        dataSource().connection.use { connection -> connection.createStatement().use { it.execute(sql) } }
    }

    fun count(sql: String): Int = dataSource().connection.use { connection ->
        connection.createStatement().use { statement -> statement.executeQuery(sql).use { it.next(); it.getInt(1) } }
    }

    /** The metadata of a passage as [mode] keeps it; a column for each key has to be named before the first passage. */
    private fun metadata(mode: MetadataStorageMode): MetadataStorageConfig = when (mode) {
        MetadataStorageMode.COMBINED_JSON -> DefaultMetadataStorageConfig.defaultConfig()
        MetadataStorageMode.COMBINED_JSONB ->
            DefaultMetadataStorageConfig.builder().storageMode(mode).columnDefinitions(listOf("metadata JSONB NULL")).build()
        MetadataStorageMode.COLUMN_PER_KEY -> DefaultMetadataStorageConfig.builder().storageMode(mode).columnDefinitions(
            listOf("kait_format", "kait_id", "kait_document", "kait_locator", "kait_scope", "kait_scope_tenant", "kait_scope_project")
                .map { "$it TEXT NULL" },
        ).build()
    }

    /** A store over [table], which it makes when it is not there; with [indexed] it also makes the store's own IVFFlat index. */
    fun store(table: String, mode: MetadataStorageMode, indexed: Boolean = index == VectorIndex.IvfFlat): PgVectorEmbeddingStore =
        PgVectorEmbeddingStore.datasourceBuilder()
            .datasource(dataSource())
            .table(table)
            .dimension(SpreadModel.DIMENSION)
            .createTable(true)
            .useIndex(indexed)
            .indexListSize(LISTS)
            .metadataStorageConfig(metadata(mode))
            .build()

    /** A new table without a passage, with the index of this run. */
    fun emptyTable(mode: MetadataStorageMode): String = newTable().also { table ->
        store(table, mode)
        if (index == VectorIndex.Hnsw) hnsw(table)
    }

    /** The table of [mode] that holds the large tenant and nothing else: what a test stored before is deleted. */
    fun tableWithBulk(mode: MetadataStorageMode): String {
        val table = bulkTables.computeIfAbsent(mode) {
            newTable().also { table ->
                val index = LangChain4jDocumentIndex(store(table, mode, indexed = false), SpreadModel())
                runBlocking { bulkPages().chunked(1_000).forEachIndexed { n, pages -> index.put("bulk-$n.pdf", pages, bulk) } }
                when (this.index) {
                    VectorIndex.None -> Unit
                    VectorIndex.Hnsw -> hnsw(table)
                    VectorIndex.IvfFlat -> store(table, mode, indexed = true)
                }
                execute("ANALYZE $table")
                println("PLAN ${this.index} $mode, $BULK passages of the large tenant, settings $settings: " + plan(table, mode))
            }
        }
        execute("DELETE FROM $table WHERE text NOT LIKE '% bulk'")
        return table
    }

    /** The scans of the plan for a search of the store's form with a scope, each with the rows its filter removed. */
    private fun plan(table: String, mode: MetadataStorageMode): String {
        val vector = List(SpreadModel.DIMENSION) { "0.125" }.joinToString(",", "[", "]")
        val tenant = if (mode == MetadataStorageMode.COLUMN_PER_KEY) "kait_scope_tenant::text" else "(metadata->>'kait_scope_tenant')::text"
        val sql = "EXPLAIN (ANALYZE, COSTS OFF, TIMING OFF) SELECT embedding_id FROM $table " +
            "WHERE round(cast(float8 (embedding <=> '$vector') as numeric), 8) <= round(2 - 2 * 0.0, 8) " +
            "AND $tenant is not null and $tenant = 'acme' ORDER BY embedding <=> '$vector' LIMIT 51"
        return dataSource().connection.use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    generateSequence { if (rows.next()) rows.getString(1).trim() else null }
                        .filter { "Scan" in it || "Removed" in it }.joinToString(" | ") { it.removePrefix("-> ").trim() }
                }
            }
        }
    }

    private fun newTable(): String = ("kait_pgv_" + UUID.randomUUID().toString().replace("-", "").take(16)).also { made += it }

    private fun hnsw(table: String) = execute("CREATE INDEX IF NOT EXISTS ${table}_hnsw ON $table USING hnsw (embedding vector_cosine_ops)")

    /** [NEAR] pages that hold the words of the tests' query and two more, and pages of eight other words each. */
    private fun bulkPages(): List<DocumentPart> = List(BULK) { n ->
        val text = when {
            n < NEAR -> "notice period thirty days ${word(n)} ${word(n / 17_576 + 3)} bulk"
            else -> (0 until 8).joinToString(" ") { word(n * 31 + it * 7919) } + " bulk"
        }
        DocumentPart(text, "page ${n % 1_000 + 1}")
    }

    private fun word(n: Int): String = buildString {
        var rest = Math.floorMod(n, 17_576)
        repeat(3) { append('a' + rest % 26); rest /= 26 }
        append("zq")
    }
}
