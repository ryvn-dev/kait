@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sql

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteConfig
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ReadOnlyDatabaseTest {
    @TempDir
    lateinit var directory: Path

    private fun connection(): Connection = ReadOnlyDatabase.sqlite(directory.salesDatabase()).connect(1.seconds)

    private fun Connection.run(sql: String) = createStatement().use { it.execute(sql) }

    @Test
    fun `the connection itself refuses every statement that writes`() {
        connection().use { connection ->
            val before = directory.contents()
            val writes = listOf(
                "INSERT INTO sales VALUES (9, 'x', 1, 1)",
                "UPDATE sales SET amount = 0",
                "DELETE FROM sales",
                "DROP TABLE sales",
                "CREATE TABLE more(x)",
                "CREATE TEMP TABLE more(x)",
                "PRAGMA user_version = 5",
                "PRAGMA application_id = 5",
                "VACUUM",
                "ATTACH '${directory.resolve("other.db")}' AS other",
                "ATTACH ':memory:' AS other",
                "VACUUM INTO '${directory.resolve("copy.db")}'",
                "SELECT load_extension('anything')",
            )
            writes.forEach { sql -> assertFailsWith<SQLException>(sql) { connection.run(sql) } }
            assertEquals(before, directory.contents())
        }
    }

    @Test
    fun `turning query_only off does not make the connection writable`() {
        connection().use { connection ->
            connection.run("PRAGMA query_only = OFF")
            assertFailsWith<SQLException> { connection.run("DELETE FROM sales") }
            assertFailsWith<SQLException> { connection.run("ATTACH ':memory:' AS other") }
        }
    }

    @Test
    fun `a driver that opens the file writable is refused and the file stays as it was`() {
        val file = directory.salesDatabase()
        val before = directory.contents()
        val database = SqliteDatabase(file.toFile()) { opened, _ -> DriverManager.getConnection("jdbc:sqlite:$opened") }

        val refused = assertFailsWith<KaitConfigurationException> { database.connect(1.seconds) }

        assertEquals("KAIT-E230", refused.code)
        assertContains(refused.message.orEmpty(), "a trial write was not refused")
        assertEquals(before, directory.contents())
    }

    @Test
    fun `a driver that ignores the limit on attached files is refused`() {
        val database = SqliteDatabase(directory.salesDatabase().toFile()) { opened, _ ->
            SQLiteConfig().apply { setReadOnly(true) }.createConnection("jdbc:sqlite:$opened")
        }

        val refused = assertFailsWith<KaitConfigurationException> { database.connect(1.seconds) }

        assertEquals("KAIT-E230", refused.code)
        assertContains(refused.message.orEmpty(), "a second database could be attached")
    }

    @Test
    fun `an application without the driver is told to add it`() {
        val withoutDriver = System.getProperty("java.class.path").split(File.pathSeparator)
            .filterNot { "sqlite-jdbc" in it }
            .map { File(it).toURI().toURL() }
        URLClassLoader(withoutDriver.toTypedArray(), ClassLoader.getPlatformClassLoader()).use { loader ->
            val companion = loader.loadClass("dev.ryvn.kait.tools.sql.ReadOnlyDatabase").getField("Companion").get(null)
            val sqlite = companion.javaClass.getMethod("sqlite", Path::class.java)

            val refused = assertFailsWith<java.lang.reflect.InvocationTargetException> {
                sqlite.invoke(companion, directory.salesDatabase())
            }.targetException

            assertContains(refused.message.orEmpty(), "KAIT-E230")
            assertContains(refused.message.orEmpty(), "org.xerial:sqlite-jdbc")
        }
    }

    @Test
    fun `a file that is missing or is no database is refused without naming its path`() {
        val text = Files.writeString(directory.resolve("notes.db"), "just some notes, long enough to look like a file".repeat(20))
        val question = directory.resolve("sales.db?mode=rw").also { directory.salesDatabase().toFile().copyTo(it.toFile()) }

        listOf(directory.resolve("missing.db"), directory, text, question).forEach { path ->
            val refused = assertFailsWith<KaitConfigurationException>("$path") { ReadOnlyDatabase.sqlite(path) }
            assertEquals("KAIT-E230", refused.code)
            assertFalse(directory.toString() in refused.message.orEmpty(), refused.message)
        }
        assertFalse(Files.exists(directory.resolve("missing.db")))
    }

    @Test
    fun `a path with spaces, percent signs and other letters is opened`() {
        val file = directory.database("a b#%20é.db", "CREATE TABLE only_here(x)")

        ReadOnlyDatabase.sqlite(file).connect(1.seconds).use { connection ->
            assertTrue(connection.createStatement().executeQuery("SELECT 1 FROM sqlite_schema WHERE name = 'only_here'").next())
        }
    }

    @Test
    fun `its text does not show the path`() {
        assertEquals("ReadOnlyDatabase(sqlite)", ReadOnlyDatabase.sqlite(directory.salesDatabase()).toString())
    }
}
