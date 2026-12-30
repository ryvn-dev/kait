@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Keeping
import dev.ryvn.kait.test.UsedFolders
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.test.runTest
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a framework runs on each connection that it opens is told apart from what a call commits. */
class ConnectionSetUpTest {
    /** A framework's database: each connection it opens runs [first] before anybody gets it, and a refusal of that is [passedOver]. */
    private class SettingUp(private val source: DataSource, private vararg val first: String, private val passedOver: () -> Unit = {}) : DataSource by source {
        override fun getConnection(): Connection = source.connection.also { connection ->
            connection.createStatement().use { statement ->
                first.forEach {
                    try {
                        statement.execute(it)
                    } catch (_: SQLException) {
                        // It is there already, or the search played a fault here.
                        passedOver()
                    }
                }
            }
        }
    }

    private suspend fun <A> search(app: suspend HostProcess.() -> A, replay: List<String> = emptyList(), scenario: EffectScenario<A>.() -> Unit): String {
        var report = ""
        val keeping = Keeping(ci = false, reason = null, folders = UsedFolders())
        verifyEffectsIn(
            app, null, replay, if (replay.isEmpty()) 1000 else 0, print = { report += it }, replayVariable = null, keeping = keeping, scenario = scenario,
        )
        return report
    }

    private suspend fun <A> found(app: suspend HostProcess.() -> A, replay: List<String> = emptyList(), scenario: EffectScenario<A>.() -> Unit): String =
        assertFailsWith<AssertionError> { search(app, replay, scenario) }.message.orEmpty()

    private val definition = "CREATE TABLE IF NOT EXISTS vectors (id TEXT)"
    private val view = "CREATE VIEW IF NOT EXISTS open AS SELECT id FROM bookings"

    private fun HostProcess.database(vararg first: String): DataSource = SettingUp(stopping(kept { newDatabase() }), *first)

    /** The same, and the test puts the row back through it, as it does where a framework has the only way to the database. */
    private fun HostProcess.filled(vararg first: String): DataSource = database(*first).also { database ->
        kept { database.connection.use { "${it.run("UPDATE bookings SET status = 'booked' WHERE id = ?", "b1")}" } }
    }

    private fun leftOut(what: String) = "\n  - a fault while a new connection sets itself up as the ones before it did, which the histories leave out: $what\n"

    // ---- What is left out ----

    @Test
    fun `what each new connection defines is no commit of the call and the report says what it left out`() = runTest {
        val report = found({ DeletingDesk(filled(definition)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report.lines().first(), "Replay it with replay = listOf(\"stop-after@commit#1\")")
        assertContains(
            report,
            """
            The history, stop-after@commit#1:
              1. The caller calls "cancel".
              2. The database carries out commit#1 (DELETE FROM bookings).
              3. The process stops right after commit#1 [stop-after@commit#1].
              4. A new process starts.
              5. The caller calls "cancel" again.
              6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).
              7. "cancel" throws NoSuchElementException: there is no booking b1.
            """.trimIndent(),
        )
        assertFalse(" (CREATE TABLE vectors)" in report, report)
        assertContains(report, leftOut("CREATE TABLE vectors"))
    }

    @Test
    fun `a pass says it too and one without such a set-up does not`() = runTest {
        val pass = search({ BookingDesk(filled(definition, view)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(pass, "\nWithout a fault the commits were: commit#1 (UPDATE bookings).\n")
        assertContains(pass.lines().first(), "Stopped before and after each commit (1), and after each answer (1)")
        assertContains(pass, leftOut("CREATE TABLE vectors, CREATE VIEW open"))
        assertFalse("sets itself up" in search({ BookingDesk(filled()) }) { call("cancel") { it.cancel("b1") } })
    }

    @Test
    fun `the first connection of a history is not known for it and those after it are`() = runTest {
        val report = found({ DeletingDesk(database(definition)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(
            report,
            """
              1. The caller calls "cancel".
              2. The database carries out commit#1 (CREATE TABLE vectors).
              3. The database carries out commit#2 (DELETE FROM bookings).
              4. The process stops right after commit#2 [stop-after@commit#2].
              5. A new process starts.
              6. The caller calls "cancel" again.
              7. The database carries out commit#3 (DELETE FROM bookings: 0 rows).
            """.trimIndent().prependIndent("  "),
        )
        assertContains(report, leftOut("CREATE TABLE vectors"))
    }

    @Test
    fun `a connection that is cut at its set-up has begun with it whether or not the database carried it out`() = runTest {
        for (fault in listOf("stop-before", "stop-after", "unsent", "lost")) {
            val report = search({ BookingDesk(database(definition)) }, listOf("$fault@commit#1")) { call("cancel") { it.cancel("b1") } }
            assertContains(report, "commit#1 (CREATE TABLE vectors)", message = fault)
            assertContains(report, "The database carries out commit#2 (UPDATE bookings).\n", message = fault)
            assertEquals(0, Regex("commit#[2-9] \\(CREATE TABLE vectors\\)").findAll(report).count(), report)
            assertContains(report, leftOut("CREATE TABLE vectors"))
        }
    }

    @Test
    fun `a connection that is cut at its set-up says nothing of what the ones after it run next`() = runTest {
        val report = search({ BookingDesk(database(definition, view)) }, listOf("stop-before@commit#1")) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertContains(report, "The database carries out commit#2 (CREATE VIEW open).\n")
        assertContains(report, "The database carries out commit#3 (UPDATE bookings).\n")
        assertFalse("commit#4" in report, report)
        assertContains(report, leftOut("CREATE TABLE vectors, CREATE VIEW open"))
    }

    @Test
    fun `no history has more than one fault at the same set-up`() = runTest {
        var here = 0
        var most = 0
        search({
            kept { listOf(1).also { here = 0 } }
            BookingDesk(SettingUp(stopping(kept { newDatabase() }), definition) { most = maxOf(most, ++here) })
        }) {
            call("cancel") { it.cancel("b1") }
            call("again") { it.cancel("b1") }
        }
        assertEquals(1, most)
    }

    @Test
    fun `a set-up that a later connection made is not told as missing`() = runTest {
        val report = found({ ClaimingDesk(database(definition)) }, listOf("stop-before@commit#1 + stop-after@commit#2")) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "Only a part of it was committed: commit#2 (UPDATE bookings). Still missing: another UPDATE bookings.")
    }

    @Test
    fun `a set-up that the database refuses is in the history`() = runTest {
        val report = found({ DeletingDesk(filled("CREATE TABLE vectors (id TEXT)")) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "  2. The database refuses CREATE TABLE vectors: SQLiteException: ")
        assertContains(report, "  3. The database carries out commit#1 (DELETE FROM bookings).")
    }

    // ---- What is not ----

    @Test
    fun `a commit that may have changed a row is never left out`() = runTest {
        for (first in listOf("INSERT INTO requests VALUES ('hello')", "DROP TABLE IF EXISTS vectors", "$definition; INSERT INTO requests VALUES ('hello')")) {
            val report = found({ DeletingDesk(filled(first)) }, listOf("stop-after@commit#2")) { call("cancel") { it.cancel("b1") } }
            assertContains(report, "The database carries out commit#1 (", message = first)
            assertContains(report, "The database carries out commit#3 (", message = first)
            assertFalse("sets itself up" in report, report)
        }
    }

    @Test
    fun `a definition that other connections do not begin with is work of the service`() = runTest {
        class Archive(private val database: DataSource) {
            fun store(id: String): String {
                database.connection.use { it.createStatement().use { sql -> sql.execute(definition) } }
                return BookingDesk(database).cancel(id)
            }
        }
        val report = search({ Archive(database()) }) {
            call("cancel") { it.store("b1") }
            call("again") { it.store("b1") }
        }
        assertContains(report, "the commits were: commit#1 (CREATE TABLE vectors), commit#2 (UPDATE bookings), commit#3 (CREATE TABLE vectors), commit#4 (only reads).")
        assertFalse("sets itself up" in report, report)
    }

    @Test
    fun `a call that is cut between two commits is not told to put a definition into their transaction`() = runTest {
        class NightsDesk(private val database: DataSource) {
            fun addNight(booking: String, request: String): String {
                if (request !in database.requests()) {
                    database.connection.use { it.run("UPDATE bookings SET status = status || ', one night more' WHERE id = ?", booking) }
                    database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", request) }
                }
                return database.connection.use { it.statusOf(booking) }.orEmpty()
            }
        }
        val nights = found({ NightsDesk(database(definition)) }, listOf("stop-after@commit#2")) { call("add a night") { it.addNight("b1", "r1") } }
        assertContains(nights, "it was cut between two commits: commit#2 (UPDATE bookings) was stored, and INSERT INTO requests was not.")
        val marked = found({ ClaimingDesk(database(definition)) }, listOf("stop-after@commit#2")) { call("cancel") { it.cancel("b1") } }
        assertContains(marked, "Only a part of it was committed: commit#2 (UPDATE bookings). Still missing: another UPDATE bookings.")
        assertTrue("commit#1 (CREATE TABLE vectors)" in marked, marked)
        assertEquals(1, Regex("CREATE TABLE vectors\\)").findAll(marked).count(), marked)
    }
}
