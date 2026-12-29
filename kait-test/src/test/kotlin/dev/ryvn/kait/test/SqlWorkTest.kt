package dev.ryvn.kait.test

import kotlin.test.Test
import kotlin.test.assertEquals

/** What a report says of the statements in a commit: verb and table, and never a value. */
class SqlWorkTest {
    @Test
    fun `a change is its verb and its table and a value is never in it`() {
        val said = mapOf(
            "INSERT INTO bookings (id, note) VALUES ('b1', 'INSERT INTO secrets')" to "INSERT INTO bookings",
            "insert into \"Hotel\".\"Bookings\" values (1)" to "INSERT INTO Hotel.Bookings",
            "/* a hint */ UPDATE bookings b SET b.status = 'x'" to "UPDATE bookings",
            "-- why\nDELETE\n  FROM bookings WHERE id = 7" to "DELETE FROM bookings",
            "MERGE INTO stock USING sales ON (true) WHEN MATCHED THEN UPDATE SET n = 1" to "MERGE INTO stock",
            "WITH gone AS (DELETE FROM bookings RETURNING *) INSERT INTO archive SELECT * FROM gone" to "DELETE FROM bookings",
            "INSERT INTO visits VALUES (1) ON CONFLICT (id) DO UPDATE SET n = 2" to "INSERT INTO visits",
            "CREATE TABLE IF NOT EXISTS rooms (id INT)" to "CREATE TABLE rooms",
            "TRUNCATE TABLE rooms" to "TRUNCATE rooms",
            "{call refund(?, ?)}" to "CALL refund",
            "VACUUM" to "VACUUM",
        )
        assertEquals(said, said.mapValues { (sql, _) -> changesIn(sql).single() })
        assertEquals(listOf("INSERT INTO a", "UPDATE b"), changesIn("INSERT INTO a VALUES (';'); UPDATE b SET x = 1; INSERT INTO a VALUES (2);"))
    }

    @Test
    fun `a statement that only reads is no change`() {
        val reads = listOf(
            "SELECT * FROM bookings WHERE note = 'UPDATE me'", "SELECT id FROM bookings FOR UPDATE", "(SELECT 1)", "SHOW TABLES",
            "WITH one AS (SELECT 1) SELECT * FROM one", "BEGIN", "SET search_path TO x", "",
        )
        assertEquals(emptyList(), reads.flatMap(::changesIn))
    }

    private fun work(vararg statements: Pair<String?, Any?>) = SqlWork().apply {
        statements.forEach { (sql, result) -> runs(sql); ended(sql, result) }
    }

    @Test
    fun `a commit says each change once and which touched no row`() {
        assertEquals("no statement", "${work()}")
        assertEquals("only reads", "${work("SELECT 1" to null)}")
        assertEquals("INSERT INTO a, UPDATE b: 0 rows", "${work("INSERT INTO a VALUES (1)" to 1, "INSERT INTO a VALUES (2)" to 1, "UPDATE b SET x = 1" to 0)}")
        assertEquals("UPDATE a, UPDATE b, UPDATE c and 2 more", "${work(*listOf("a", "b", "c", "d", "e").map { "UPDATE $it SET x = 1" to 1 }.toTypedArray())}")
        assertEquals(listOf("UPDATE a"), work("UPDATE a SET x = 1" to 0, "UPDATE a SET x = 2" to 3, "DELETE FROM b" to 0, "SELECT 1" to null).changes)
    }

    @Test
    fun `a count that the driver does not give is no count of zero`() {
        assertEquals("INSERT INTO a", "${work("INSERT INTO a VALUES (?)" to intArrayOf(-2, -2))}")
        assertEquals("INSERT INTO a: 0 rows", "${work("INSERT INTO a VALUES (?)" to longArrayOf(0, 0))}")
        assertEquals("INSERT INTO a", "${work("INSERT INTO a VALUES (1) RETURNING id" to true)}")
        assertEquals("a statement", "${work(null to null)}")
        assertEquals("CREATE TABLE a", "${work("CREATE TABLE a (id INT)" to 0)}")
    }
}
