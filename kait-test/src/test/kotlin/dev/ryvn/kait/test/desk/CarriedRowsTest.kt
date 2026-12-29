@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Payouts
import dev.ryvn.kait.test.VerifyEffects
import dev.ryvn.kait.test.verifyEffectsIn
import dev.ryvn.kait.test.verifyWritesIn
import kotlinx.coroutines.test.runTest
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a search says when a history begins with the rows that the one before it left. */
class CarriedRowsTest {
    private suspend fun <A> search(app: suspend HostProcess.() -> A, replay: List<String> = emptyList(), scenario: EffectScenario<A>.() -> Unit): String {
        var report = ""
        verifyEffectsIn(app, null, replay, if (replay.isEmpty()) 1000 else 0, print = { report += it }, replayVariable = null, scenario = scenario)
        return report
    }

    private suspend fun <A> failure(app: suspend HostProcess.() -> A, scenario: EffectScenario<A>.() -> Unit): String =
        assertFailsWith<AssertionError> { search(app, emptyList(), scenario) }.message.orEmpty()

    private val everyRow = "Put every row back to its start inside kept: delete it and insert it again, as an INSERT that passes over a row which is there " +
        "leaves it changed. Or give each history a database of its own: app = { BookingDesk(stopping(kept { newDatabase() })) }."

    /** Makes a sentence for a guest of whatever the desk throws, as an endpoint does. */
    private fun told(answer: () -> String): String = try {
        answer()
    } catch (refused: NoSuchElementException) {
        "Sorry: ${refused.message}"
    }

    private fun HostProcess.on(database: DataSource): DataSource = stopping(kept { database })

    // ---- What is no pass any more ----

    @Test
    fun `a desk that deletes is not passed when one database serves every history`() = runTest {
        val one = newDatabase()
        assertEquals(
            """
            verifyEffects cannot search: commit#1 did not do the same in two runs without a fault, so a run with a stop has nothing to be compared with.
            The first commit that differs:
              first run:   commit#1 (DELETE FROM bookings: 1 row)
              second run:  commit#1 (DELETE FROM bookings: 0 rows)
            The first answer that differs:
              first run:   "cancel" was told "cancelled"
              second run:  "cancel" was told "Sorry: there is no booking b1"
            Compared: the verb and the table of each change, and how many rows it touched.
            What to do: most likely the second run met the rows as the first one left them. $everyRow If the rows are at their start each time, look in the service for a random choice, for a change that only the time decides, for two commits at the same moment, or for something that outlives a history, such as a static field. An answer may be another one in each run, such as an id or a time; what a commit does may not.
            """.trimIndent(),
            failure({ DeletingDesk(on(one)) }) { call("cancel") { desk -> told { desk.cancel("b1") } } },
        )

        val found = failure({ DeletingDesk(on(newDatabase())) }) { call("cancel") { desk -> told { desk.cancel("b1") } } }
        assertContains(found.lines().first(), "verifyEffects found a counterexample.")
        assertContains(found, "right after commit#1 (DELETE FROM bookings). After that \"cancel\" was told \"Sorry: there is no booking b1\".")
    }

    @Test
    fun `a desk that throws in the second run, or commits nothing in it, is told of the rows too`() = runTest {
        val one = newDatabase()
        assertContains(
            failure({ DeletingDesk(on(one)) }) { call("cancel") { it.cancel("b1") } },
            """
              second run:  commit#1 (DELETE FROM bookings: 0 rows)
            The first answer that differs:
              first run:   "cancel" was told "cancelled"
              second run:  "cancel" was refused with NoSuchElementException: there is no booking b1
            """.trimIndent(),
        )

        val other = newDatabase()
        val said = failure({ ClaimingDesk(on(other)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(said.lines().first(), "the scenario does not go the same way each time, even without a fault: event 3 was commit#1 (UPDATE bookings) and then missing.")
        assertTrue(said.endsWith("\nA commit that only one of the runs has means most often that the second met the rows as the first one left them. $everyRow"), said)
    }

    @Test
    fun `a repaired desk is not passed on a booking that an earlier history cancelled`() = runTest {
        val one = newDatabase()
        val said = failure({ BookingDesk(on(one)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(said, "\n  first run:   commit#1 (UPDATE bookings: 1 row)\n  second run:  commit#1 (only reads)\nCompared: ")

        val other = newDatabase()
        val frank = failure({ FrankDesk(on(other)) }) { call("cancel") { it.cancel("b1") } }
        assertContains(frank, "\n  first run:   \"cancel\" was told \"Booking b1 is cancelled.\"\n  second run:  \"cancel\" was told \"Booking b1 was already cancelled.\"\n")
    }

    @Test
    fun `the two runs without a fault are compared, and no history in which a commit breaks`() = runTest {
        val one = newDatabase()
        val refused = assertFailsWith<AssertionError> {
            search({ DeletingDesk(on(one)) }, listOf("lost@commit#1", "unsent@commit#1")) { call("cancel") { desk -> told { desk.cancel("b1") } } }
        }
        assertContains(refused.message.orEmpty(), "verifyEffects cannot search: commit#1 did not do the same in two runs without a fault")

        val pass = search({ BookingDesk(on(newDatabase())) }) { call("cancel") { it.cancel("b1") } }
        assertContains(pass, "verifyEffects: no counterexample found in ")
        for (fault in listOf("lost", "unsent")) assertContains(pass, Regex("\n  [1-9][0-9]* x $fault: "))
    }

    @Test
    fun `a seed that passes over a row leaves it cancelled and one that puts it back does not`() = runTest {
        val one = newDatabase()
        fun seeded(vararg seed: String): DataSource = one.also { it.connection.use { seeding -> seeding.createStatement().use { sql -> seed.forEach(sql::executeUpdate) } } }
        val insert = "INSERT INTO bookings VALUES ('b1', 'booked')"
        assertContains(
            failure({ BookingDesk(stopping(kept { seeded("$insert ON CONFLICT DO NOTHING") })) }) { call("cancel") { it.cancel("b1") } },
            "second run:  commit#1 (only reads)",
        )
        val pass = search({ BookingDesk(stopping(kept { seeded("DELETE FROM bookings", insert) })) }) { call("cancel") { it.cancel("b1") } }
        assertContains(pass.lines().first(), "verifyEffects, effects only: ")
    }

    @Test
    fun `another number of rows is another change, also when each run touched one`() = runTest {
        /** Notes in the booking that somebody asked and then cancels it, both with an UPDATE of one table, and tells everybody the same. */
        class AskedDesk(private val database: DataSource, private val due: String = "booked") {
            fun cancel(id: String): String = database.transaction { connection ->
                connection.run("UPDATE bookings SET status = status WHERE id = ?", id)
                connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ? AND status = '$due'", id)
                "cancelled"
            }
        }
        val differs = "\n  first run:   commit#1 (UPDATE bookings: 2 rows)\n  second run:  commit#1 (UPDATE bookings: 1 row)\nCompared: "
        val one = newDatabase()
        assertContains(failure({ AskedDesk(on(one)) }) { call("cancel") { it.cancel("b1") } }, differs)

        // The rows are at their start each time, and something like the time decides whether the second update meets one.
        var runs = 0
        val said = failure({ AskedDesk(on(newDatabase()), if (runs++ % 2 == 0) "booked" else "nothing") }) { call("cancel") { it.cancel("b1") } }
        assertContains(said, differs)
        assertContains(said, "for a change that only the time decides")
    }

    @Test
    fun `an insert that the database refuses the second time is not the same insert`() = runTest {
        /** Takes the refusal of a key that is there for the sign that somebody has booked. */
        class InsertingDesk(private val database: DataSource) {
            fun book(id: String): String = try {
                database.connection.use { it.run("INSERT INTO bookings VALUES (?, 'booked')", id) }
                "booked"
            } catch (_: SQLException) {
                "somebody has booked $id"
            }
        }
        val one = newDatabase()
        val said = failure({ InsertingDesk(on(one)) }) { call("book") { it.book("b2") } }
        assertContains(said, "\n  first run:   commit#1 (INSERT INTO bookings: 1 row)\n  second run:  commit#1 (INSERT INTO bookings: refused by the database)\n")

        val pass = search({ InsertingDesk(on(one)) }) { call("book") { it.book("b2") } }
        assertContains(pass.lines().first(), "show: commit#1 (INSERT INTO bookings: refused by the database). ")
    }

    @Test
    fun `a batch of which the database refuses a part may have changed rows`() = runTest {
        /** Books several at once and passes over a refusal, which leaves what came before it in the batch. */
        class BatchDesk(private val database: DataSource) {
            fun book(vararg ids: String): String = database.connection.use { connection ->
                connection.prepareStatement("INSERT INTO bookings VALUES (?, 'booked')").use { insert ->
                    ids.forEach { insert.setString(1, it); insert.addBatch() }
                    runCatching { insert.executeBatch() }
                }
                "booked"
            }
        }
        val pass = search({ BatchDesk(on(newDatabase())) }) { call("book") { it.book("b2", "b1") } }
        assertFalse("this pass may say little" in pass, pass)
        assertContains(pass, "\nThe driver gave no number of rows for INSERT INTO bookings (commit#1), ")
    }

    @Test
    fun `the rows that a client asks for after execute are counted`() = runTest {
        /** Runs a statement as some libraries do: execute, and then a question for the number of rows. */
        fun Connection.asked(sql: String): Int = createStatement().use { statement ->
            statement.execute(sql)
            statement.updateCount.also { statement.execute("PRAGMA user_version = 1") }
        }
        val delete = "DELETE FROM bookings WHERE id = 'b1'"
        fun answer(rows: Int) = if (rows == 0) "there is no booking" else "cancelled"
        val differs = "\n  first run:   commit#1 (DELETE FROM bookings: 1 row)\n  second run:  commit#1 (DELETE FROM bookings: 0 rows)\n"

        val one = newDatabase()
        assertContains(failure({ on(one) }) { call("cancel") { own -> own.connection.use { answer(it.asked(delete)) } } }, differs)
        val other = newDatabase()
        assertContains(failure({ on(other) }) { call("cancel") { own -> own.transaction { answer(it.asked(delete)) } } }, differs)
    }

    @Test
    fun `what the service commits while it starts has to be the same too`() = runTest {
        val one = newDatabase()
        val said = failure({ on(one).also { it.connection.use { start -> start.run("UPDATE bookings SET status = 'open' WHERE id = ? AND status = 'booked'", "b1") } } }) {
            call("cancel") { own -> own.connection.use { it.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", "b1") } }
        }
        assertContains(said, "commit#1 did not do the same")
        assertContains(said, "\n  first run:   commit#1 (UPDATE bookings: 1 row)\n  second run:  commit#1 (UPDATE bookings: 0 rows)\nCompared: ")
    }

    @Test
    fun `verifyWrites compares the commits of the application's own database as well`() = runTest {
        val one = newDatabase()
        val said = assertFailsWith<AssertionError> {
            verifyWritesIn(null, { clock -> InMemoryExecutionStore(clock = clock) }, { BookingDesk(on(one)) }, print = {}, replayVariable = null) {
                call("cancel") { it.cancel("b1") }
            }
        }.message.orEmpty()
        assertContains(said.lines().first(), "verifyWrites cannot search: commit#1 did not do the same in two runs without a fault")
    }

    @Test
    fun `a test in Java is told in Java`() {
        val one = newDatabase()
        val said = assertFailsWith<AssertionError> { VerifyEffects.of { BookingDesk(it.on(one)) }.call("cancel") { desk -> desk.cancel("b1") }.run() }.message.orEmpty()
        assertContains(said, "a database of its own: VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase())))).")
    }

    // ---- What stays a pass, and what its lines say ----

    @Test
    fun `an honest desk may answer with another id in each run`() = runTest {
        /** Gives a request a number of its own, and the same one to who asks again. */
        class NumberingDesk(private val database: DataSource) {
            fun request(booking: String): String = database.transaction { connection ->
                connection.statusOf(booking) ?: "request ${UUID.randomUUID()}".also { number ->
                    connection.run("INSERT INTO bookings VALUES (?, '$number')", booking)
                }
            }
        }
        val pass = search({ NumberingDesk(on(newDatabase())) }) { call("request") { it.request("b2") } }
        assertContains(pass, "what \"request\" answers, which differs from run to run")
        assertContains(pass, Regex("\nTwo runs without a fault got different answers: \"request\" was told \"request [-0-9a-f]+\" in the first and told \"request [-0-9a-f]+\" in the second\\."))
        assertContains(pass, "verifyEffects: no counterexample found in ")
        assertFalse("this pass may say little" in pass, pass)
        assertFalse("gave no number of rows" in pass, pass)
    }

    @Test
    fun `a pass shows the two answers of a desk that only adds, which the rows it adds do not tell apart`() = runTest {
        /** Notes each request and says how many there were before, so a guest who asks again after a stop is told otherwise. */
        class AddingDesk(private val database: DataSource) {
            fun cancel(id: String): String = database.transaction { connection ->
                val before = connection.createStatement().use { all -> all.executeQuery("SELECT count(*) FROM requests").use { it.next(); it.getInt(1) } }
                connection.run("INSERT INTO requests (id) VALUES (?)", id)
                if (before == 0) "cancelled" else "cancelled before"
            }
        }
        val one = newDatabase()
        assertContains(
            search({ AddingDesk(on(one)) }) { call("cancel") { it.cancel("b1") } },
            "\nTwo runs without a fault got different answers: \"cancel\" was told \"cancelled\" in the first and told \"cancelled before\" in the second. So what this " +
                "call answers after a stop was not compared. That is right for an id or a time. If the second run met rows that the first one left, this pass misses " +
                "faults: put every row back to its start inside kept.\n",
        )
        assertContains(failure({ AddingDesk(on(newDatabase())) }) { call("cancel") { it.cancel("b1") } }, "After that \"cancel\" was told \"cancelled before\".")
    }

    @Test
    fun `two long answers are shown where they part`() = runTest {
        val rules = "Free until a day before. ".repeat(20)
        val pass = search({ BookingDesk(on(newDatabase())) }) { call("cancel") { it.cancel("b1") + ". $rules Request ${UUID.randomUUID()}" } }
        assertContains(pass, Regex("\"cancel\" was told \"\\.\\.\\..*Request [-0-9a-f]+\" in the first and told \"\\.\\.\\..*Request [-0-9a-f]+\" in the second\\."))
    }

    @Test
    fun `verifyWrites without a database to stop says nothing of answers`() = runTest {
        var report = ""
        verifyWritesIn(null, { clock -> InMemoryExecutionStore(clock = clock) }, { Payouts(store, system) }, budget = 4, print = { report += it }, replayVariable = null) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            call("look") { "look ${UUID.randomUUID()}" }
        }
        assertContains(report, "verifyWrites: no counterexample found in ")
        assertFalse("got different answers" in report, report)
        assertFalse("this pass may say little" in report, report)
    }

    @Test
    fun `a pass in which no call changed a row says so first`() = runTest {
        val one = newDatabase().also { BookingDesk(it).cancel("b1") }
        val little = "verifyEffects: this pass may say little. No call changed a row, as far as the statements show: commit#1 (only reads). If one should, an earlier " +
            "run may have left that row changed: put every row back to its start inside kept, or give each history a database of its own. "
        assertTrue(search({ BookingDesk(on(one)) }) { call("cancel") { it.cancel("b1") } }.startsWith("${little}verifyEffects, effects only: "))
        assertTrue(search({ BookingDesk(on(one)) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }.startsWith("${little}Only the histories of replay "))

        val deletes = search({ DeletingDesk(on(one)) }) { call("cancel") { desk -> told { desk.cancel("b7") } } }
        assertContains(deletes.lines().first(), "show: commit#1 (DELETE FROM bookings: 0 rows). ")
    }

    @Test
    fun `a definition and a commit at the start are no change of a call`() = runTest {
        val one = newDatabase().also { BookingDesk(it).cancel("b1") }
        fun prepared(database: DataSource) = database.also { it.connection.use { own -> own.createStatement().use { sql -> sql.executeUpdate("CREATE TABLE IF NOT EXISTS notes (id TEXT)") } } }
        assertContains(
            search({ on(one) }) { call("cancel") { own -> BookingDesk(prepared(own)).cancel("b1") } }.lines().first(),
            "show: commit#1 (CREATE TABLE notes), commit#2 (only reads). ",
        )
        assertContains(search({ prepared(on(one)) }) { call("look") { BookingDesk(it).status("b1") } }.lines().first(), "show: none of them made a commit. ")
    }

    @Test
    fun `a row that the start changes is no change of a call`() = runTest {
        val one = newDatabase().also { BookingDesk(it).cancel("b1") }
        fun started(database: DataSource) = database.also { it.connection.use { own -> own.createStatement().use { sql -> sql.executeUpdate("INSERT INTO requests VALUES ('r1')") } } }
        assertContains(
            search({ BookingDesk(started(on(one))) }) { call("cancel") { it.cancel("b1") } }.lines().first(),
            "this pass may say little. No call changed a row, as far as the statements show: commit#2 (only reads). ",
        )
    }

    @Test
    fun `a pass says for which change the driver gave no number of rows`() = runTest {
        /** Deletes with the row as the result, which has no count. */
        class ReturningDesk(private val database: DataSource) {
            fun cancel(id: String): String = database.transaction { connection ->
                connection.prepareStatement("DELETE FROM bookings WHERE id = ? RETURNING id").use {
                    it.setString(1, id)
                    it.executeQuery().use { row -> if (row.next()) "cancelled" else "there is no booking $id" }
                }
            }
        }
        val one = newDatabase()
        assertContains(
            search({ ReturningDesk(on(one)) }) { call("cancel") { it.cancel("b1") } },
            "\nThe driver gave no number of rows for DELETE FROM bookings (commit#1), so of that only the verb and the table were compared in the two runs " +
                "without a fault. Rows that an earlier history left changed would not show there: put every row back to its start inside kept.\n",
        )
    }
}
