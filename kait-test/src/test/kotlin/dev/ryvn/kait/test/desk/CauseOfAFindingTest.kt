@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.verifyEffectsIn
import io.quarkus.arc.ClientProxy
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.test.runTest
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport
import javax.sql.DataSource
import kotlin.concurrent.thread
import kotlin.io.path.createDirectory
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What a framework says when its pool has no place left. */
private const val NO_PLACE = "Unable to acquire JDBC Connection [Sorry, acquisition timeout!]"

/** A report says why the search thinks what it says: what each commit did, the answers that differ, the exception, and what to do. */
class CauseOfAFindingTest {
    private suspend fun <A> search(
        app: suspend HostProcess.() -> A,
        replay: List<String> = emptyList(),
        scenario: EffectScenario<A>.() -> Unit,
    ): String {
        var report = ""
        verifyEffectsIn(app, null, replay, if (replay.isEmpty()) 1000 else 0, print = { report += it }, replayVariable = null, scenario = scenario)
        return report
    }

    private suspend fun <A> failure(app: suspend HostProcess.() -> A, replay: List<String> = emptyList(), scenario: EffectScenario<A>.() -> Unit): AssertionError =
        assertFailsWith<AssertionError> { search(app, replay, scenario) }

    private suspend fun <A> found(app: suspend HostProcess.() -> A, replay: List<String> = emptyList(), scenario: EffectScenario<A>.() -> Unit): String =
        failure(app, replay, scenario).message.orEmpty()

    private fun HostProcess.database(): DataSource = stopping(kept { newDatabase() })

    // ---- What a commit did ----

    @Test
    fun `a commit of a database that has a name says it`() = runTest {
        class TwoDesk(private val bookings: DataSource, private val payments: DataSource) {
            fun cancel(id: String): String {
                payments.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return BookingDesk(bookings).cancel(id)
            }
        }
        val report = search(
            { TwoDesk(database(), stopping(kept { listOf(newDatabase()) }.single(), rows = null, name = "payments")) },
            listOf("stop-before@commit#1"),
        ) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "  2. The process stops just before commit#1 in payments (INSERT INTO requests), and what it had not committed is rolled back")
        assertContains(report, "The database carries out commit#3 (UPDATE bookings).")
        assertContains(found({ stopping(newDatabase(), null, " ") }) { call("x") { } }, "stopping got a blank name.")
    }

    @Test
    fun `the last line of a finding names the commits at which the other histories break`() = runTest {
        class Twice(private val database: DataSource) {
            fun cancel(id: String): String {
                database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return "request ${database.requests().size}"
            }
        }
        val report = found({ Twice(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("again") { it.cancel("b1") }
        }
        assertContains(report, "of which 4 break a rule: stop-after@commit#1 (INSERT INTO requests), stop-after@commit#2 (INSERT INTO requests), " +
            "lost@commit#1 (INSERT INTO requests), lost@commit#2 (INSERT INTO requests). Those with two")
    }

    // ---- What to do ----

    /** A desk that keeps what it began in [begun], which no stop clears. */
    private class HastyDesk(private val database: DataSource, private val begun: MutableSet<String>) {
        fun cancel(id: String): String = if (begun.add(id)) BookingDesk(database).cancel(id) else "in progress"
    }

    @Test
    fun `when nothing was committed at the stop the advice is to look for what outlived it`() = runTest {
        val report = found({ HastyDesk(database(), kept { mutableSetOf() }) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report.lines().first(), "stop-before@commit#1")
        assertContains(report, "What to do: Nothing that the call does was committed when the process stopped, and still a repeat did not go as the first call does.")
        assertFalse("both answers are true" in report, report)
    }

    /** Adds a booking; [again] makes the answer for one that is there. */
    private class AddingDesk(private val database: DataSource, private val again: (SQLException) -> String) {
        fun add(id: String): String = try {
            database.connection.use { it.run("INSERT INTO bookings VALUES (?, 'booked')", id) }
            "added"
        } catch (refused: SQLException) {
            again(refused)
        }
    }

    @Test
    fun `an answer that passes on the refusal of the database is not offered as true`() = runTest {
        val raw = found({ AddingDesk(database()) { "That did not work: ${it.message}" } }) { call("add") { it.add("b2") } }
        assertContains(raw, "The database refuses commit#2 (INSERT INTO bookings): SQLiteException: [SQLITE_CONSTRAINT_PRIMARYKEY]")
        assertFalse("both answers are true" in raw, raw)
        val honest = found({ AddingDesk(database()) { "b2 is there already" } }) { call("add") { it.add("b2") } }
        assertContains(honest, "\nOnly if both answers are true, say so in the scenario, and the search takes them for the same: sameAnswer(\"add\")")
        assertTrue(honest.indexOf("The history, ") < honest.indexOf("Only if both answers"), honest)
    }

    // ---- After a stop ----

    /** Binds a transaction to the thread, and frees the thread after an exception of the driver and after no error, as some do. */
    private object Transactions {
        val current = ThreadLocal<Connection?>()

        fun <T> run(database: DataSource, work: (Connection) -> T): T {
            check(current.get() == null) { "a transaction is running on this thread" }
            val connection = database.connection.also { it.autoCommit = false }
            current.set(connection)
            val result = work(connection)
            try {
                connection.commit()
            } catch (failed: Exception) {
                current.remove()
                throw IllegalStateException("The transaction was rolled back", failed)
            }
            current.remove()
            connection.close()
            return result
        }
    }

    @Test
    fun `a transaction manager cleans up after a stop so the next process begins its own`() = runTest {
        class ManagedDesk(private val database: DataSource) {
            fun cancel(id: String): String = Transactions.run(database) { it.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", id); "cancelled" }
        }
        assertContains(search({ ManagedDesk(database()) }) { call("cancel") { it.cancel("b1") } }, "no counterexample found")
    }

    // ---- Why it cannot search ----

    private class Answers {
        fun next(id: String): Nothing = throw IllegalStateException("\n  no answer for $id\n  was set up", IllegalArgumentException("$id is unknown"))
    }

    @Test
    fun `a call that throws without a fault is told with its message, its place, its cause and the way to it`() = runTest {
        val failure = failure({ BookingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { Answers().next("b7") }
        }
        val report = failure.message.orEmpty()
        assertContains(
            report,
            "verifyEffects cannot search: call(\"look\") throws without any fault: IllegalStateException: no answer for b7 was set up, at ",
        )
        assertContains(report, "CauseOfAFindingTest.kt:")
        assertContains(report, ". Its cause is IllegalArgumentException: b7 is unknown, at ")
        assertContains(
            report,
            "\nHow it went:\n  1. The caller calls \"cancel\".\n  2. The database carries out commit#1 (UPDATE bookings).\n  3. \"cancel\" returns \"cancelled\".\n" +
                "  4. The caller calls \"look\", which throws IllegalStateException: no answer for b7.",
        )
        assertEquals("b7 is unknown", failure.cause?.cause?.message)
    }

    @Test
    fun `a service that goes another way each time shows both answers and names no model of Kait`() = runTest {
        var visits = 0
        class Counting(private val desk: BookingDesk) {
            fun cancel(id: String): String = if (++visits % 2 == 0) "come back later" else desk.cancel(id)
        }
        val report = found({ Counting(BookingDesk(database())) }) { call("cancel") { it.cancel("b1") } }
        assertContains(
            report,
            "verifyEffects cannot search: the scenario does not go the same way each time, even without a fault: event 3 was commit#1 (UPDATE bookings) and then missing.\n" +
                "The first answer that differs:\n  before:  \"cancel\" was told \"cancelled\"\n  now:     \"cancel\" was told \"come back later\"\n" +
                "The first step that differs, number 2:\n  before:  The database carries out commit#1 (UPDATE bookings)\n",
        )
        assertContains(report, "\nWhat to look for: Build everything the service keeps inside the app block.")
        assertFalse("FakeModel" in report, report)
        assertFalse("a process was stopped" in report, report)
    }

    @Test
    fun `what a stop left behind for the next history is named as the thing to look for`() = runTest {
        var left = false
        class Leaving(private val own: BookingDesk, private val desk: BookingDesk) {
            fun cancel(id: String): String {
                if (own.status(id) == "cancelled") return "cancelled"
                if (left) return "no transaction is running"
                try {
                    return desk.cancel(id)
                } catch (stopped: SQLException) {
                    if (own.status(id) == "cancelled") left = true
                    throw stopped
                }
            }
        }
        val report = found({
            val own = kept { newDatabase().also { new -> new.connection.use { it.run("INSERT INTO bookings VALUES (?, 'booked')", "b2") } } }
            Leaving(BookingDesk(own), BookingDesk(stopping(own)))
        }) {
            call("first") { it.cancel("b1") }
            call("second") { it.cancel("b2") }
        }
        assertContains(report, "verifyEffects cannot search: the scenario does not go the same way each time")
        assertContains(report, "\n  before:  \"first\" was told \"cancelled\"\n  now:     \"first\" was told \"no transaction is running\"\n")
        assertContains(report, "\nWhat to look for: a process was stopped in an earlier history, and something of it may still be there: a transaction or a session")
    }

    @Test
    fun `a pool that ran out after the stops is named with what to do`() = runTest {
        var left = false
        class Starved(private val own: BookingDesk, private val desk: BookingDesk) {
            fun cancel(id: String): String {
                if (own.status(id) == "cancelled") return "cancelled"
                if (left) throw SQLException(NO_PLACE)
                try {
                    return desk.cancel(id)
                } catch (stopped: SQLException) {
                    if (own.status(id) == "cancelled") left = true
                    throw stopped
                }
            }
        }
        val report = found({
            val own = kept { newDatabase().also { new -> new.connection.use { it.run("INSERT INTO bookings VALUES (?, 'booked')", "b2") } } }
            Starved(BookingDesk(own), BookingDesk(stopping(own)))
        }) {
            call("first") { it.cancel("b1") }
            call("second") { it.cancel("b2") }
        }
        assertContains(report, ranOut("the history stop-after@commit#1") + alone("stop-after@commit#1"))
        assertContains(report, "\n  6. The caller calls \"second\", which throws SQLException: $NO_PLACE.\n")
        assertFalse("a transaction or a session that is open" in report, report)
    }

    // ---- A pool that ran out inside a history ----

    /** The places that are left in a pool which lives through every stop. */
    private class Places(var left: Int) {
        fun take() {
            if (left <= 0) throw SQLException(NO_PLACE)
        }
    }

    /** A desk of a framework that keeps running: a call that is cut takes a place of its pool for good. */
    private class PooledDesk(private val places: Places, private val asks: Boolean = true, private val cancelling: (String) -> String) {
        fun cancel(id: String): String {
            if (asks) places.take()
            return try {
                cancelling(id)
            } catch (cut: SQLException) {
                places.left--
                throw cut
            }
        }
    }

    private fun ranOut(where: String) = "verifyEffects cannot search: the service could not get a connection to its database, so its pool ran out, in $where.\n" +
        "This is no finding about what the service writes: a pool that lives through the stops carries what earlier histories left in it, and a fault that is " +
        "played while it opens a connection can leave a place counted as in use.\nWhat to do, the most likely first: let kept take its connection from the same " +
        "DataSource as the service, so that what a new connection runs first is known before the first call and no fault is played there; raise the limit of the " +
        "pool in the configuration of the test, on Quarkus with quarkus.datasource.jdbc.max-size=1000; or start the framework, with its pool, in the app block. " +
        "If none of these helps, the service itself may not give a connection back"

    private fun alone(history: String) = " after a failure: look for that in this history, run alone with KAIT_VERIFY_REPLAY=\"$history\".\nHow it went:\n"

    @Test
    fun `a pool that runs out inside a history is no finding and is named with what to do`() = runTest {
        for ((places, history) in listOf(4 to "unsent@commit#1", 5 to "stop-before@commit#1 + stop-after-answer@cancel#2")) {
            val left = Places(places)
            val failure = failure({ PooledDesk(left, cancelling = BookingDesk(database())::cancel) }) { call("cancel") { it.cancel("b1") } }
            val report = failure.message.orEmpty()
            assertContains(report, ranOut("the history $history") + alone(history) + "  1. The caller calls \"cancel\".\n")
            assertContains(report, " again, which throws SQLException: $NO_PLACE.")
            assertFalse("counterexample" in report, report)
            assertEquals(NO_PLACE, failure.cause?.message)
        }

        val telling = Places(1)
        val told = found({ PooledDesk(telling, cancelling = BookingDesk(database())::cancel) }) {
            call("cancel") {
                try {
                    it.cancel("b1")
                } catch (refused: SQLException) {
                    if (telling.left > 0) throw refused else "That did not work: ${refused.message}"
                }
            }
        }
        assertContains(told, alone("stop-before@commit#1") + "  1. The caller calls \"cancel\".\n")
        assertContains(told, "\n  4. The caller calls \"cancel\" again, which returns \"That did not work: $NO_PLACE\".")
    }

    @Test
    fun `a pool that runs out as the service starts or as a rule is checked is no finding either`() = runTest {
        val starting = Places(1)
        val atStart = found({ starting.take(); PooledDesk(starting, asks = false, BookingDesk(database())::cancel) }) { call("cancel") { it.cancel("b1") } }
        assertContains(atStart, ranOut("the history stop-before@commit#1") + alone("stop-before@commit#1"))
        val checking = Places(1)
        val atRule = found({ PooledDesk(checking, asks = false, BookingDesk(database())::cancel) }) {
            call("cancel") { it.cancel("b1") }
            invariant("the booking is cancelled") {
                try {
                    checking.take()
                } catch (refused: SQLException) {
                    throw IllegalStateException("The rows could not be read", refused)
                }
            }
        }
        assertContains(atRule, ranOut("the history stop-before@commit#1") + alone("stop-before@commit#1"))
        assertContains(atRule, "\n  7. The check of \"the booking is cancelled\" throws IllegalStateException: The rows could not be read.")
    }

    @Test
    fun `a history that is played again and meets a pool that ran out says the same`() = runTest {
        /** Refuses each call from the history numbered [from] on. */
        fun refusing(from: Int): suspend HostProcess.() -> PooledDesk {
            var histories = 0
            return { PooledDesk(Places(if (kept { listOf(++histories) }.single() < from) 100 else 0), cancelling = BookingDesk(database())::cancel) }
        }
        val dir = createTempDirectory("kept")
        dir.resolve("histories").createDirectory().resolve("one.txt").writeText("verifyEffects  stop-after@commit#1\n")
        val inside = Places(1)
        val reports = listOf(
            found({ PooledDesk(inside, cancelling = BookingDesk(database())::cancel) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } },
            found(refusing(from = 3), listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } },
            found(refusing(from = 3)) { call("cancel") { it.cancel("b1") }; keep(dir) },
        )
        for (report in reports) assertContains(report, ranOut("the history stop-after@commit#1") + alone("stop-after@commit#1"))
        val second = found(refusing(from = 2)) { call("cancel") { it.cancel("b1") } }
        assertContains(second, ranOut("a run without a fault") + ".\nHow it went:\n  1. The caller calls \"cancel\", which throws SQLException: $NO_PLACE.\n")
    }

    @Test
    fun `what was found before the pool ran out stands`() = runTest {
        class ListingDesk(private val places: Places, private val database: DataSource) {
            val desk = PooledDesk(places, asks = false, FrankDesk(database)::cancel)

            fun list(): String {
                places.take()
                return "1 booking"
            }
        }
        val places = Places(1)
        val report = found({ ListingDesk(places, database()) }, listOf("stop-after@commit#1")) {
            call("cancel") { it.desk.cancel("b1") }
            call("list") { it.list() }
        }
        assertContains(report, "Found: The process stopped right after commit#1 (UPDATE bookings). After that \"cancel\" was told \"Booking b1 was already cancelled.\".")
    }

    @Test
    fun `a connection that broke is no pool that ran out though a framework says it in the same words`() = runTest {
        class Framework(private val database: DataSource, private val keeps: Boolean, private val work: (DataSource) -> String) {
            private val held = if (keeps) database.connection else null

            fun cancel(): String = try {
                work(if (held == null) database else object : DataSource by database { override fun getConnection(): Connection = held })
            } catch (broken: SQLException) {
                throw IllegalStateException("Could not open JDBC Connection for transaction", broken)
            }
        }
        val holding = found({ Framework(database(), keeps = true) { it.connection.run("UPDATE bookings SET status = 'cancelled' WHERE id = ?", "b1"); "cancelled" } }, listOf("lost@commit#1")) {
            call("cancel") { it.cancel() }
        }
        assertContains(holding, "found a counterexample")
        assertContains(holding, "The service goes on with the connection that broke.")
        val frank = found({ Framework(database(), keeps = false) { FrankDesk(it).cancel("b1") } }, listOf("lost@commit#1")) { call("cancel") { it.cancel() } }
        assertContains(frank, "After that \"cancel\" was told \"Booking b1 was already cancelled.\".")
    }

    // ---- A proxy that a container made ----

    private interface Desk {
        fun cancel(id: String): String
    }

    /** Stands for the one bean of a container: the same proxy for ever, and behind it the [bean] of now. */
    private class ProxiedDesk : Desk, ClientProxy {
        var bean: BookingDesk? = null

        override fun cancel(id: String): String = bean!!.cancel(id)

        override fun arc_contextualInstance(): Any = bean!!
    }

    @Test
    fun `the same proxy with a new object behind it is a service that starts again`() = runTest {
        val proxy = ProxiedDesk()
        val report = search({ proxy.also { it.bean = BookingDesk(database()) } }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "no counterexample found")
        assertContains(report.lines().first(), "Not rebuilt by app { }: static fields, files, threads and other systems.")
    }

    @Test
    fun `the same object behind a proxy is told as what it is`() = runTest {
        class Switched : ClientProxy {
            lateinit var database: DataSource
            private val bean = Any()

            fun cancel(id: String): String = BookingDesk(database).cancel(id)

            override fun arc_contextualInstance(): Any = bean
        }
        val proxy = Switched()
        val report = found({ proxy.also { it.database = database() } }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "the app block gives back the same object each time, behind the proxy that its container made, so what it keeps in memory outlives the stop.")
    }

    @Test
    fun `a proxy that says nothing is taken and the first line says so`() = runTest {
        lateinit var bean: BookingDesk
        val proxy = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Desk::class.java)) { _, _, args -> bean.cancel(args[0] as String) } as Desk
        val report = search({ bean = BookingDesk(database()); proxy }) { call("cancel") { it.cancel("b1") } }
        assertContains(report.lines().first(), "It gave a proxy that does not say which object is behind it: check that a new process gets a new one.")
    }

    // ---- A stop on another thread ----

    /** A desk behind a server: its own thread does the work, and nobody answers when that fails. */
    private class ServedDesk(private val desk: DeletingOrNot, private val await: (CompletableFuture<String>) -> String) {
        fun interface DeletingOrNot {
            fun cancel(id: String): String
        }

        fun cancel(id: String): String {
            val answer = CompletableFuture<String>()
            thread(name = "server") { runCatching { desk.cancel(id) }.onSuccess(answer::complete) }
            return await(answer)
        }
    }

    @Test
    fun `a client that waits for a process that stopped on the thread of a server is not left waiting`() = runBlocking {
        val began = TimeSource.Monotonic.markNow()
        val report = search({ ServedDesk(BookingDesk(database())::cancel) { it.get() } }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertContains(
            report,
            """
              3. The process stops right after commit#1 [stop-after@commit#1].
              4. "cancel" still waits for an answer: the process stopped on another thread than the one of the call. Nobody answers it any more, so the search ends the wait.
              5. A new process starts.
            """.trimIndent().prependIndent("  "),
        )
        assertContains(report, "\"cancel\" returns \"cancelled\"")
        assertTrue(began.elapsedNow() < 10.seconds, "${began.elapsedNow()}")
        assertFalse(Thread.currentThread().isInterrupted)
    }

    @Test
    fun `a call that suspends is not left waiting either`() = runBlocking {
        class Suspending(private val desk: BookingDesk) {
            suspend fun cancel(id: String): String = suspendCancellableCoroutine { continuation ->
                thread { runCatching { desk.cancel(id) }.onSuccess { continuation.resumeWith(Result.success(it)) } }
            }
        }
        val report = search({ Suspending(BookingDesk(database())) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "Nobody answers it any more, so the search ends the wait.")
        assertContains(report, "\"cancel\" returns \"cancelled\"")
    }

    @Test
    fun `a wait that cannot be ended is reported with its time and the thread`() = runBlocking {
        val report = search(
            {
                ServedDesk(BookingDesk(database())::cancel) { answer ->
                    val until = System.nanoTime() + 3.seconds.inWholeNanoseconds
                    while (!answer.isDone && System.nanoTime() < until) {
                        Thread.interrupted()
                        LockSupport.parkNanos(10_000_000)
                    }
                    if (answer.isDone) answer.get() else error("no answer in 3 seconds")
                }
            },
            listOf("stop-after@commit#1"),
        ) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "\nSlow: \"cancel\" waited 3s for an answer after the process had stopped on another thread, \"server\", and the search could not end that wait. ")
        assertContains(report, "Give the client in the call a short time limit")
    }

    @Test
    fun `an exception that reaches the caller in time says nothing of threads`() = runBlocking {
        val pool = Executors.newSingleThreadExecutor()
        class Pooled(private val desk: BookingDesk) {
            fun cancel(id: String): String = try {
                pool.submit<String> { desk.cancel(id) }.get()
            } catch (failed: ExecutionException) {
                throw failed.cause!!
            }
        }
        val report = search({ Pooled(BookingDesk(database())) }, listOf("stop-after@commit#1")) { call("cancel") { it.cancel("b1") } }
        pool.shutdown()
        assertFalse("still waits" in report, report)
        assertFalse("Slow:" in report, report)
    }
}
