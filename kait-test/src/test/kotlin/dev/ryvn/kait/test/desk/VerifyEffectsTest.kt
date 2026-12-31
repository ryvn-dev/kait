@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.Keeping
import dev.ryvn.kait.test.UsedFolders
import dev.ryvn.kait.test.verifyEffects
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import javax.sql.DataSource
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** What `verifyEffects` finds in a service with a database of its own, what it passes, and what it asks of a test. */
class VerifyEffectsTest {
    private suspend fun <A> search(
        app: suspend HostProcess.() -> A,
        keyLifetime: Duration? = null,
        replay: List<String> = emptyList(),
        budget: Int = 1000,
        keeping: Keeping = Keeping(ci = false, reason = null, folders = UsedFolders()),
        scenario: EffectScenario<A>.() -> Unit,
    ): String {
        var report = ""
        verifyEffectsIn(app, keyLifetime, replay, budget, print = { report += it }, replayVariable = null, keeping = keeping, scenario = scenario)
        return report
    }

    private suspend fun <A> found(
        app: suspend HostProcess.() -> A,
        keyLifetime: Duration? = null,
        replay: List<String> = emptyList(),
        budget: Int = 1000,
        keeping: Keeping = Keeping(ci = false, reason = null, folders = UsedFolders()),
        scenario: EffectScenario<A>.() -> Unit,
    ): String = assertFailsWith<AssertionError> { search(app, keyLifetime, replay, budget, keeping, scenario) }.message.orEmpty()

    private fun assertFound(report: String, rule: String, history: String) = assertEquals(
        "verifyEffects found a counterexample. Broken rule: $rule. This is a rule of Kait. Replay it with replay = listOf(\"$history\")",
        report.lines().first(),
    )

    private fun HostProcess.database(): DataSource = stopping(kept { newDatabase() })

    private fun HostProcess.payments() = Payments { order, cents, key -> system.actBlocking(key) { "receipt for $cents of $order" } }

    private val stopRule = "A stop changes nothing that a caller is told"
    private val onceRule = "One idempotency key takes effect once"
    private val refusedRule = "A call that is refused to the end took no effect"

    // ---- What it finds, and the repair of each ----

    @Test
    fun `a desk that deletes tells the guest who asks again that there is no booking and one that keeps a status does not`() = runTest {
        val report = found({ DeletingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, stopRule, "stop-after@commit#1")
        assertContains(report, "refused to the end, 8 days later, with NoSuchElementException: there is no booking b1. Without a stop it is told \"cancelled\".")
        assertContains(report, "Add  replay = listOf(\"stop-after@commit#1\")  to verifyEffects(...) and leave it there")
        assertContains(
            search({ BookingDesk(database()) }) {
                call("cancel") { it.cancel("b1") }
                call("look") { it.status("b1") }
            },
            "verifyEffects: no counterexample found in ",
        )
    }

    @Test
    fun `a claim that is committed before the work refuses the guest for ever`() = runTest {
        val report = found({ ClaimingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, stopRule, "stop-after@commit#1")
        assertContains(report, "IllegalStateException: booking b1 is already being cancelled")
    }

    @Test
    fun `a confirmed change that was only in memory is undone by a restart`() = runTest {
        val report = found({ RememberingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
        }
        assertFound(report, stopRule, "stop-after-answer@cancel#1")
        assertContains(report, "After that \"look\" was told \"booked\". Without a stop it is told \"cancelled\".")
    }

    @Test
    fun `a refund is paid twice after a stop until the provider drops the repeated key`() = runTest {
        val report = found({ RefundDesk(database(), payments()) }) { call("refund") { it.refund("o1", 50) } }
        assertFound(report, onceRule, "stop-after@act#1")
        assertContains(
            report,
            """
            The history, stop-after@act#1:
              1. The caller calls "refund".
              2. The outside system gets a call with key "refund o1".
              3. The write with key "refund o1" takes effect.
              4. The process stops right after that call, before it does anything with the answer [stop-after@act#1].
              5. A new process starts.
              6. The caller calls "refund" again.
              7. The outside system gets a call with key "refund o1".
              8. The write with key "refund o1" takes effect, for the second time.
            """.trimIndent(),
        )
        assertContains(report, "Send the same idempotency key each time")
        assertContains(report, "keyLifetime = 24.hours")
        assertFalse("lease" in report, report)

        val pass = search({ RefundDesk(database(), payments()) }, keyLifetime = 24.hours) { call("refund") { it.refund("o1", 50) } }
        assertContains(pass, " x lost: a commit or a wrapped call takes effect and its answer is lost")
    }

    @Test
    fun `a lost answer leaves the caller with an error for ever although the refund was made`() = runTest {
        val replay = listOf("lost@act#1")
        val report = found({ ClaimingRefundDesk(database(), payments()) }, 24.hours, replay, budget = 0) { call("refund") { it.refund("o1", 50) } }
        assertFound(report, refusedRule, "lost@act#1")
        assertContains(
            report,
            "Found: The answer to the call with key \"refund o1\" was lost. After that \"refund\" was refused to the end, 8 days later, with " +
                "IllegalStateException: o1 is already being refunded, although \"refund o1\" took effect.",
        )
        assertContains(report, "send it again under the same idempotency key")
        assertContains(search({ RefundDesk(database(), payments()) }, 24.hours, replay, budget = 0) { call("refund") { it.refund("o1", 50) } }, "no counterexample")
    }

    @Test
    fun `an honest answer that it could not find out is no finding`() = runTest {
        val app: suspend HostProcess.() -> HonestRefundDesk = { HonestRefundDesk(database(), payments()) }
        assertContains(search(app, keyLifetime = 24.hours) { call("refund") { it.refund("o1", 50) } }, "no counterexample found")
        val played = search(app, 24.hours, listOf("lost@act#1"), budget = 0) { call("refund") { it.refund("o1", 50) } }
        assertContains(played, "\"refund\" returns \"I could not find out whether o1 was refunded. A person looks at it.\"")
    }

    @Test
    fun `a new key for each attempt is found although the provider drops repeats`() = runTest {
        class NewKeyDesk(private val payments: Payments) {
            fun refund(order: String): String {
                payments.refund(order, 50, key = "refund $order ${System.nanoTime()}")
                return "refunded"
            }
        }
        val report = found({ NewKeyDesk(payments()) }, 24.hours) { call("refund") { it.refund("o1") } }
        assertContains(report.lines().first(), "Broken rule: The same business write is not made under two keys.")
        assertContains(report, "Make the key from the business id")
    }

    @Test
    fun `a call that suspends is wrapped by act`() = runTest {
        class Mailer(private val send: suspend (String) -> Int) {
            suspend fun confirm(id: String): String = "sent as ${send(id)}"
        }
        val report = found({ Mailer { id -> system.act("mail $id") { 250 } } }) { call("confirm") { it.confirm("b1") } }
        assertFound(report, onceRule, "stop-after@act#1")
        assertContains(search({ Mailer { id -> system.act("mail $id") { 250 } } }, Duration.INFINITE) { call("confirm") { it.confirm("b1") } }, "no counterexample found")
    }

    // ---- Another answer that is as true ----

    @Test
    fun `an honest answer in other words is a finding that says how to accept it`() = runTest {
        val report = found({ FrankDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, stopRule, "stop-after@commit#1")
        assertContains(
            report,
            "After that \"cancel\" was told \"Booking b1 was already cancelled.\". Without a stop it is told \"Booking b1 is cancelled.\".",
        )
        assertContains(
            report,
            "  7. \"cancel\" returns \"Booking b1 was already cancelled.\".\nOnly if both answers are true, say so in the scenario, and the search takes them " +
                "for the same: sameAnswer(\"cancel\") { _, repeat -> repeat == \"Booking b1 was already cancelled.\" }\nSearched: ",
        )
    }

    @Test
    fun `an answer that the scenario accepts passes and the report counts it`() = runTest {
        val report = search({ FrankDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, repeat -> repeat == "Booking b1 was already cancelled." }
        }
        assertContains(report, "no counterexample found")
        assertContains(report, " of them a caller was told something else than without a fault, which sameAnswer of the scenario accepts: \"cancel\".")
        assertFalse("sameAnswer" in search({ BookingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, _ -> error("asked about answers that are equal") }
        })
    }

    @Test
    fun `sameAnswer is asked with both answers and accepts only what it says`() = runTest {
        val asked = mutableSetOf<Pair<String, String>>()
        val report = found({ FrankDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { first, repeat -> asked += first to repeat; repeat == "cancelled" }
        }
        assertFound(report, stopRule, "stop-after@commit#1")
        assertEquals(setOf("Booking b1 is cancelled." to "Booking b1 was already cancelled."), asked)
    }

    @Test
    fun `sameAnswer excuses no refusal and no second effect`() = runTest {
        val refused = found({ DeletingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { _, _ -> true }
        }
        assertFound(refused, stopRule, "stop-after@commit#1")
        assertFalse("both answers are true" in refused, refused)
        val twice = found({ RefundDesk(database(), payments()) }) {
            call("refund") { it.refund("o1", 50) }
            sameAnswer("refund") { _, _ -> true }
        }
        assertFound(twice, onceRule, "stop-after@act#1")
    }

    @Test
    fun `a finding with more than another answer does not offer to accept it`() = runTest {
        val report = found({ RememberingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            call("look") { it.status("b1") }
            invariant("a confirmed cancellation holds") { assertEquals("cancelled", it.status("b1")) }
        }
        assertContains(report, "After that \"look\" was told \"booked\".")
        assertFalse("both answers are true" in report, report)
    }

    @Test
    fun `answers that differ each time are compared by what sameAnswer says of them`() = runTest {
        class Numbered(private val desk: (String) -> String) {
            fun cancel(id: String) = "${desk(id)}, number ${System.nanoTime()}"
        }
        val same: EffectScenario<Numbered>.() -> Unit = {
            call("cancel") { it.cancel("b1") }
            sameAnswer("cancel") { first, repeat -> first.substringBefore(", number") == repeat.substringBefore(", number") }
        }
        assertContains(search({ Numbered(BookingDesk(database())::cancel) }, scenario = same), "no counterexample found")
        assertFound(found({ Numbered(FrankDesk(database())::cancel) }, scenario = same), stopRule, "stop-after@commit#1")
        assertContains(search({ Numbered(FrankDesk(database())::cancel) }) { call("cancel") { it.cancel("b1") } }, "no counterexample found")
    }

    @Test
    fun `sameAnswer for a call that is not there and one said twice are refused`() = runTest {
        val unknown = assertFailsWith<IllegalArgumentException> {
            search({ BookingDesk(database()) }) {
                call("cancel") { it.cancel("b1") }
                sameAnswer("cancle") { _, _ -> true }
            }
        }
        assertEquals("sameAnswer(\"cancle\") names no call of this scenario. Its calls are \"cancel\".", unknown.message)
        val twice = assertFailsWith<IllegalArgumentException> {
            search({ BookingDesk(database()) }) {
                call("cancel") { it.cancel("b1") }
                repeat(2) { sameAnswer("cancel") { _, _ -> true } }
            }
        }
        assertEquals("sameAnswer(\"cancel\") is there twice. Say once which answers of a call are the same.", twice.message)
    }

    // ---- What is thrown and is no exception ----

    @Test
    fun `an error of the application is the outcome of its call and the search goes on`() = runTest {
        class Unfinished(private val desk: BookingDesk) {
            fun cancel(id: String): String {
                if (desk.status(id) == "cancelled") TODO("answer a guest who asks again")
                return desk.cancel(id)
            }
        }
        val report = found({ Unfinished(BookingDesk(database())) }) { call("cancel") { it.cancel("b1") } }
        assertFound(report, stopRule, "stop-after@commit#1")
        assertContains(report, "refused to the end, 8 days later, with NotImplementedError: An operation is not implemented: answer a guest who asks again.")

        val always = found({ BookingDesk(database()) }) { call("cancel") { TODO("the whole desk") } }
        assertContains(always, "verifyEffects cannot search: call(\"cancel\") throws without any fault: NotImplementedError: ")

        val check = found({ BookingDesk(database()) }) {
            call("cancel") { it.cancel("b1") }
            invariant("the desk is finished") { TODO("the check") }
        }
        assertContains(check.lines().first(), "Broken rule: the desk is finished. This is your rule. It breaks without a fault.")
    }

    @Test
    fun `an error after which the JVM may not go on ends the search as it is`() = runTest {
        val death = Class.forName("java.lang.ThreadDeath").getDeclaredConstructor().newInstance() as Error
        for (fatal in listOf(OutOfMemoryError("the heap"), NoClassDefFoundError("a/Missing"), ExceptionInInitializerError("a static field"), death)) {
            val thrown = assertFailsWith<Error> {
                search({ BookingDesk(database()) }) { call("cancel") { desk -> if (desk.status("b1") == "cancelled") throw fatal else desk.cancel("b1") } }
            }
            assertEquals(fatal.javaClass, thrown.javaClass)
            assertFalse(thrown is AssertionError, "$thrown")
        }
        val overflow = found({ BookingDesk(database()) }) {
            call("cancel") { desk -> if (desk.status("b1") == "cancelled") throw StackOverflowError() else desk.cancel("b1") }
        }
        assertFound(overflow, stopRule, "stop-after@commit#1")
    }

    // ---- Replay, and the files of keep ----

    @Test
    fun `each history that is played can be played again from its text`() = runTest {
        val histories = listOf("stop-before@act#1", "stop-after@act#1", "stop-before@commit#1", "stop-after@commit#1 + stop-after-answer@refund#2", "lost@act#1 + stop-after@act#2")
        val report = search({ RefundDesk(database(), payments()) }, 24.hours, histories, budget = 0) { call("refund") { it.refund("o1", 50) } }
        assertContains(report, "verifyEffects: no counterexample in the 5 replayed histories. Nothing was searched (budget = 0).")
        histories.forEach { assertContains(report, "The history, $it:") }
        assertFalse("Never reached" in report, report)
    }

    @Test
    fun `a fault that only verifyWrites plays is refused by name`() = runTest {
        val refused = assertFailsWith<IllegalArgumentException> {
            search({ RefundDesk(database(), payments()) }, replay = listOf("late@act#1")) { call("refund") { it.refund("o1", 50) } }
        }
        assertEquals(
            "verifyEffects cannot replay \"late@act#1\": it does not play late. It plays stop-before, stop-after, stop-after-answer, lost, and unsent at a commit; " +
                "verifyWrites plays the rest.",
            refused.message,
        )
    }

    @Test
    fun `keep writes the history and the rules without the settings of an agent`(@TempDir dir: Path) = runTest {
        val scenario: EffectScenario<RefundDesk>.() -> Unit = {
            call("refund") { it.refund("o1", 50) }
            keep(dir)
        }
        assertContains(found({ RefundDesk(database(), payments()) }, scenario = scenario).lines().first(), "Its history is in $dir")
        assertContains(dir.resolve("histories").listDirectoryEntries().single().readText(), "\nverifyEffects  stop-after@act#1\n")

        val pass = search({ RefundDesk(database(), payments()) }, 24.hours, scenario = scenario)
        assertContains(pass, ", 1 kept in $dir")
        val file = dir.resolve("histories").listDirectoryEntries().single().fileName
        assertContains(
            pass,
            "\nThe kept history was played first and breaks no rule of this search any more: $file (stop-after@act#1): \"refund\" was told " +
                "\"refunded\". That is what the callers are told now; whether it is right, the search does not know.\n",
        )
        val promises = dir.resolve("promises.txt").readText()
        assertContains(promises, "fault  lost  searched")
        assertContains(promises, "rule  \"$refusedRule\"  searched")
        assertFalse("A write stored as failed" in promises, promises)
        assertContains(search({ RefundDesk(database(), payments()) }, 24.hours, scenario = scenario), "hold: none changed.")
    }

    @Test
    fun `the promises name the calls whose other answers are accepted and lose that one only when somebody says so`(@TempDir dir: Path) = runTest {
        val strict: EffectScenario<BookingDesk>.() -> Unit = {
            call("cancel") { it.cancel("b1") }
            keep(dir)
        }
        search({ BookingDesk(database()) }, scenario = strict)
        val promises = dir.resolve("promises.txt")
        assertContains(promises.readText(), "rule  \"$stopRule\"  searched\n")
        val loosened = found({ BookingDesk(database()) }) {
            strict()
            sameAnswer("cancel") { _, _ -> true }
        }
        assertContains(loosened, "the rule \"$stopRule\" is checked now except for other answers of cancel")
    }

    // ---- What a pass says ----

    @Test
    fun `the first line of a pass says that only effects were searched and what was not played`() = runTest {
        val booking = search({ BookingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertEquals(
            "verifyEffects, effects only: no record of the service was read. Stopped before and after each commit (1), and after " +
                "each answer (1), then started again; callers without an answer asked again. Lost the answer of each commit (1), and each commit (1) " +
                "before it arrived. Not played: a commit that the database refuses; a write outside the database, which actBlocking(...) would wrap; a " +
                "caller who has an answer and asks again; two callers at once. Not rebuilt by app { }: static fields, files, threads and other systems.",
            booking.lines().first(),
        )
        assertFalse("verifyWrites" in booking, booking)
        assertFalse("Not established" in booking, booking)
        val refund = search({ RefundDesk(database(), payments()) }, 24.hours) { call("refund") { it.refund("o1", 50) } }.lines().first()
        assertContains(refund, "Stopped before and after each commit (1) and each wrapped call (1), and after each answer (1), then started again")
        assertContains(refund, "Lost the answer of each commit (1) and each wrapped call (1), and each commit (1) before it arrived. Not played: ")
        assertContains(refund, "; a wrapped call that never arrives or takes effect late; ")
    }

    @Test
    fun `a pass names what each commit did so that one that only read is seen`() = runTest {
        val changed = search({ BookingDesk(database()) }) { call("cancel") { it.cancel("b1") }; call("again") { it.cancel("b1") } }
        assertEquals("Without a fault the commits were: commit#1 (UPDATE bookings), commit#2 (only reads).", changed.lines()[1])
        val many = search({ BookingDesk(database()) }, budget = 1) { repeat(10) { n -> call("cancel $n") { it.cancel("b1") } } }.lines()[1]
        assertContains(many, "commit#1 (UPDATE bookings), commit#2 (only reads), ")
        assertTrue(many.endsWith("commit#8 (only reads), and 2 more that are not named here, of which 2 changed no row."), many)
        val none = search({ Payments { order, cents, key -> system.actBlocking(key) { "$cents of $order" } } }, 24.hours) { call("pay") { it.refund("o1", 5, "o1") } }
        assertFalse("the commits were" in none, none)
    }

    @Test
    fun `what to store is said for what the commit did and a deleted row only where one was deleted`() = runTest {
        class NotingDesk(private val database: DataSource) {
            fun note(id: String): String {
                check(id !in database.requests()) { "$id is there" }
                database.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", id) }
                return "noted"
            }
        }
        val record = "the repeat does not know that it was done. The row it wrote is the record: look for it before writing again, by the values that each repeat sends"
        val deleted = "such as a status in place of a deleted row"
        val inserts = found({ NotingDesk(database()) }) { call("note") { it.note("r1") } }
        assertContains(inserts, "What to do: What the call did was committed before its answer got out, and $record")
        assertFalse(deleted in inserts, inserts)
        val updates = found({ FrankDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertContains(updates, record)
        assertFalse(deleted in updates, updates)
        val deletes = found({ DeletingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertContains(deletes, deleted)
        assertFalse("The row it wrote" in deletes, deletes)
    }

    @Test
    fun `it runs in runBlocking and says nothing of runTest`() = runBlocking {
        val report = search({ BookingDesk(database()) }) { call("cancel") { it.cancel("b1") } }
        assertContains(report, "no counterexample found")
        assertFalse("runTest" in report, report)
    }

    // ---- The first mistakes ----

    @Test
    fun `a service with nothing to stop at is told the ways to give the search a point`() = runTest {
        val report = found({ BookingDesk(kept { newDatabase() }) }) { call("cancel") { it.cancel("b1") } }
        assertEquals(
            "verifyEffects cannot search: there is nothing to stop at: the service got no database from stopping(...), and none of the calls reached " +
                "an actBlocking(...). One of the two is enough. If it writes to its own database, hand it that through stopping: " +
                "app = { BookingDesk(stopping(kept { newDatabase() })) }. If its write leaves the database, such as a payment or a mail, wrap that " +
                "one call: system.actBlocking(\"refund o1 50\") { payments.refund(\"o1\", 50) }. Where a framework opens the connections, name " +
                "dev.ryvn.kait.test.StoppingDriver as its JDBC driver in the configuration of the test. Where the service calls DriverManager itself, " +
                "search while StoppingDriver.replaceDrivers() is open (docs/guide/verify.md, \"A service that calls DriverManager\").",
            report,
        )
    }

    @Test
    fun `a service that uses another database than the one from stopping is told so`() = runTest {
        val report = found({
            val own = kept { newDatabase() }
            stopping(own)
            BookingDesk(own)
        }) { call("cancel") { it.cancel("b1") } }
        assertEquals(
            "verifyEffects cannot search: the database that stopping(...) gave saw no commit, so there is no point to stop at. The service most likely " +
                "uses another DataSource: give it what stopping(...) returns, not the one you passed in; in a framework put it in place of the " +
                "DataSource bean, or, where JTA commits below that bean, below its pool as the JDBC driver. If it has the right one, let a call of the " +
                "scenario change something in it, or leave stopping(...) out.",
            report,
        )
    }

    @Test
    fun `a service that is not started again after a stop is told to build it or to say how`() = runTest {
        class Context(var desk: RememberingDesk)

        var opened: Context? = null
        val once = found({ opened ?: Context(RememberingDesk(database())).also { opened = it } }) { call("cancel") { it.desk.cancel("b1") } }
        val refilled = found({
            val database = database()
            kept { Context(RememberingDesk(database)) }.also { it.desk = RememberingDesk(database) }
        }) { call("cancel") { it.desk.cancel("b1") } }
        assertEquals(once, refilled)
        assertEquals(
            "verifyEffects cannot search: the service does not start again after a stop: the app block gives back the same object each time, so what it " +
                "keeps in memory outlives the stop. Build the service inside the block, app = { BookingDesk(stopping(kept { newDatabase() })) }. If it " +
                "starts again in another way, such as by closing the context of a framework and opening a new one, say how in the scenario: " +
                "restart { ... }, which returns the service.",
            once,
        )
    }

    @Test
    fun `restart may give back the same object when it says how the service starts again`() = runTest {
        class Context(var desk: BookingDesk)

        lateinit var opened: Context
        val report = search({ Context(BookingDesk(database())).also { opened = it } }) {
            restart { opened.also { it.desk = BookingDesk(database()) } }
            call("cancel") { it.desk.cancel("b1") }
        }
        assertContains(report.lines().first(), "Not rebuilt by restart { }: the application itself: it gave back the same object")
    }

    @Test
    fun `the public function prints a pass and throws a finding`() = runTest {
        verifyEffects(app = { BookingDesk(database()) }, budget = 3) { call("cancel") { it.cancel("b1") } }
        val failure = assertFailsWith<AssertionError> { verifyEffects(app = { DeletingDesk(database()) }) { call("cancel") { it.cancel("b1") } } }
        assertTrue(failure.message.orEmpty().startsWith("verifyEffects found a counterexample."))
    }
}
