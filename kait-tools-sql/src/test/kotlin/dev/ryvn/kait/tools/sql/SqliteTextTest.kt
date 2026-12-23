package dev.ryvn.kait.tools.sql

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SqliteTextTest {
    private fun inner(text: String) = sqliteSelect(text).removePrefix("SELECT * FROM (\n").removeSuffix("\n)")

    @Test
    fun `a name in double quotes is written in backticks and nothing else changes`() {
        assertEquals("SELECT `Unit Price` FROM t", inner("SELECT \"Unit Price\" FROM t"))
        assertEquals("SELECT `a\"b```", inner("SELECT \"a\"\"b`\""))
        listOf(
            "SELECT 'say \"hi\"', 'it''s \"x\"' FROM t",
            "SELECT [a \"b\"], `c \"d\"` FROM t",
            "SELECT 1 -- \"not a name\"\n + 2",
            "SELECT 1 /* \"not a name\" ; */ + 2",
            "SELECT x'0AFF', a->>'$.b' FROM t",
        ).forEach { assertEquals(it, inner(it)) }
    }

    @Test
    fun `one statement may end in semicolons and a second one is refused`() {
        assertEquals("SELECT 1", inner("SELECT 1;"))
        assertEquals("SELECT 1 -- done", inner("SELECT 1;; -- done"))
        assertEquals("SELECT ';'", inner(";SELECT ';'"))
        listOf("SELECT 1; SELECT 2", "SELECT 1; DROP TABLE t", "SELECT 1); DROP TABLE t; --").forEach { text ->
            assertContains(assertFailsWith<RefusedQuery>(text) { sqliteSelect(text) }.message.orEmpty(), "more than one statement")
        }
        listOf("", "  \n", ";", "-- nothing").forEach { text ->
            assertContains(assertFailsWith<RefusedQuery>(text) { sqliteSelect(text) }.message.orEmpty(), "no statement")
        }
    }

    @Test
    fun `a pragma table is refused in every form a table name can take`() {
        listOf(
            "pragma_database_list", "PRAGMA_Database_List", "\"pragma_database_list\"", "[pragma_database_list]",
            "`pragma_database_list`", "'pragma_database_list'", "main.pragma_database_list", "pragma_table_info('t')",
        ).forEach { table ->
            assertContains(
                assertFailsWith<RefusedQuery>(table) { sqliteSelect("SELECT * FROM $table") }.message.orEmpty(),
                "is not a table of this database",
            )
        }
        assertEquals("SELECT 'see pragma_x', apragma_b FROM t", inner("SELECT 'see pragma_x', apragma_b FROM t"))
    }
}
