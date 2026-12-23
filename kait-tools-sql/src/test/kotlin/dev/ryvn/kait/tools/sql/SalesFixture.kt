@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

internal const val ENDLESS =
    "WITH RECURSIVE n(x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM n) SELECT count(*) FROM n"

/** Creates the database [name] in this directory with [statements], through an ordinary writable connection. */
internal fun Path.database(name: String, vararg statements: String): Path {
    val file = resolve(name)
    DriverManager.getConnection("jdbc:sqlite:$file").use { connection ->
        connection.createStatement().use { statement -> statements.forEach(statement::execute) }
    }
    return file
}

internal fun Path.salesDatabase(): Path = database(
    "sales.db",
    "CREATE TABLE sales(id INTEGER PRIMARY KEY, region TEXT NOT NULL, amount REAL, \"Unit Price\" NUMERIC)",
    "INSERT INTO sales VALUES (1, 'North', 10.5, 3), (2, 'South', 20, NULL), (3, 'North', 5, 7)",
    "CREATE VIEW totals AS SELECT region, sum(amount) AS total FROM sales GROUP BY region",
)

/** The bytes of every file in this directory, by name. */
internal fun Path.contents(): Map<String, List<Byte>> =
    listDirectoryEntries().associate { it.name to Files.readAllBytes(it).toList() }

/** The kit's tools as an adapter calls them: a failed call throws what the agent would turn into an error result. */
internal class Kit<C>(private val context: C, register: ToolsBuilder<C>.() -> Unit) {
    private val tools = ToolsBuilder<C>().apply(register).buildManaged()

    val names: List<String> = tools.map { it.name }

    fun description(tool: String): String = tools.single { it.name == tool }.description

    suspend fun call(tool: String, arguments: JsonObjectBuilder.() -> Unit = {}): String =
        tools.single { it.name == tool }.call(buildJsonObject(arguments), context)

    suspend fun query(sql: String, fromRow: Long? = null): String = call("sql_query") {
        put("sql", sql)
        if (fromRow != null) put("fromRow", fromRow)
    }
}
