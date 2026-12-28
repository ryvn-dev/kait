@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.desk

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.EffectScenario
import dev.ryvn.kait.test.HostProcess
import dev.ryvn.kait.test.verifyEffectsIn
import kotlinx.coroutines.test.runTest
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** What a small agent framework does with whatever its tool throws, a stop included. */
enum class OnToolFailure {
    /** It throws an exception of its own. */
    Rethrow,

    /** It throws an error of its own that is no exception; outside a stop such an error ends the search, as in `verifyWrites`. */
    RethrowAsError,

    /** It hands the message to the model as the tool's result, and the model answers the caller. */
    TellTheModel,

    /** It tells the model too, and the model asks for the tool once more before it answers. */
    TryAgain,
}

class ToolFailed(cause: Throwable) : RuntimeException("The tool failed: ${cause.message}", cause)

class HostBroke(cause: Throwable) : Error("The host broke: ${cause.message}", cause)

/** A host as an agent framework is one: it finds the tool for the request, runs it, and has the model answer from its result. */
class WrappingHost(private val onFailure: OnToolFailure, private val tool: (String) -> String) {
    fun chat(text: String): String {
        val result = result(text)
        if (onFailure == OnToolFailure.TryAgain && result.startsWith("ERROR")) return answer(result(text))
        return answer(result)
    }

    private fun result(text: String): String = try {
        tool(text.substringAfterLast(' '))
    } catch (failure: Throwable) {
        when (onFailure) {
            OnToolFailure.Rethrow -> throw ToolFailed(failure)
            OnToolFailure.RethrowAsError -> throw HostBroke(failure)
            else -> "ERROR ${failure.message}"
        }
    }

    private fun answer(result: String): String = if (result.startsWith("ERROR")) "Sorry, I could not do that." else "Done: $result."
}

/** A host that wraps whatever a tool throws cannot turn a stop into an answer: the search goes by its own flag. */
class WrappingHostTest {
    private suspend fun <A> search(
        app: suspend HostProcess.() -> A,
        keyLifetime: Duration? = null,
        replay: List<String> = emptyList(),
        scenario: EffectScenario<A>.() -> Unit,
    ): String {
        var report = ""
        verifyEffectsIn(app, keyLifetime, replay, if (replay.isEmpty()) 1000 else 0, print = { report += it }, replayVariable = null, scenario = scenario)
        return report
    }

    private fun HostProcess.database(): DataSource = stopping(kept { newDatabase() })

    private fun HostProcess.refundHost(onFailure: OnToolFailure): WrappingHost {
        val desk = RefundDesk(database(), { order, cents, key -> system.actBlocking(key) { "receipt for $cents of $order" } })
        return WrappingHost(onFailure) { order -> desk.refund(order, 50) }
    }

    @Test
    fun `a desk that is right passes behind every host`() = runTest {
        for (onFailure in OnToolFailure.entries) {
            val report = search({ WrappingHost(onFailure, BookingDesk(database())::cancel) }) { call("chat") { it.chat("Please cancel b1") } }
            assertContains(report, "no counterexample found", message = "$onFailure")
        }
    }

    @Test
    fun `the answer of a stopped process reaches nobody and the caller asks the next one`() = runTest {
        for (onFailure in OnToolFailure.entries) {
            val report = search({ WrappingHost(onFailure, BookingDesk(database())::cancel) }, replay = listOf("stop-after@commit#1")) {
                call("chat") { it.chat("Please cancel b1") }
            }
            assertContains(
                report,
                """
                The history, stop-after@commit#1:
                  1. The caller calls "chat".
                  2. The database carries out commit#1.
                  3. The process stops right after commit#1 [stop-after@commit#1].
                  4. A new process starts.
                  5. The caller calls "chat" again.
                """.trimIndent(),
                message = "$onFailure",
            )
            assertContains(report, "\"chat\" returns \"Done: cancelled.\"", message = "$onFailure")
            assertFalse("Sorry" in report, "$onFailure: $report")
        }
    }

    @Test
    fun `a desk that forgets what it did is found behind every host`() = runTest {
        for (onFailure in OnToolFailure.entries - OnToolFailure.RethrowAsError) {
            val report = assertFailsWith<AssertionError>("$onFailure") {
                search({ WrappingHost(onFailure, DeletingDesk(database())::cancel) }) { call("chat") { it.chat("Please cancel b1") } }
            }.message.orEmpty()
            assertContains(report.lines().first(), "Broken rule: A stop changes nothing that a caller is told.", message = "$onFailure")
            assertContains(report.lines().first(), "stop-after@commit#1", message = "$onFailure")
        }
        val told = assertFailsWith<AssertionError> {
            search({ WrappingHost(OnToolFailure.TellTheModel, DeletingDesk(database())::cancel) }) { call("chat") { it.chat("Please cancel b1") } }
        }.message.orEmpty()
        assertContains(told, "After that \"chat\" was told \"Sorry, I could not do that.\". Without a stop it is told \"Done: cancelled.\"")
    }

    @Test
    fun `a stop after the refund pays twice behind every host and a kept key repairs it`() = runTest {
        for (onFailure in OnToolFailure.entries - OnToolFailure.RethrowAsError) {
            val report = assertFailsWith<AssertionError>("$onFailure") {
                search({ refundHost(onFailure) }) { call("chat") { it.chat("Please refund o1") } }
            }.message.orEmpty()
            assertContains(report.lines().first(), "Broken rule: One idempotency key takes effect once.", message = "$onFailure")
            assertContains(search({ refundHost(onFailure) }, 24.hours) { call("chat") { it.chat("Please refund o1") } }, "no counterexample found", message = "$onFailure")
        }
    }

    @Test
    fun `what a stopped host still tries is not stored`() = runTest {
        lateinit var database: DataSource
        class Diligent(private val desk: BookingDesk, private val notes: DataSource) {
            fun cancel(id: String): String = try {
                desk.cancel(id)
            } catch (failure: Throwable) {
                runCatching { notes.connection.use { it.run("INSERT INTO requests (id) VALUES (?)", "failed: $id") } }
                "I could not cancel $id"
            }
        }
        search(
            {
                val own = kept { newDatabase().also { database = it } }
                val stopping = stopping(own)
                Diligent(BookingDesk(stopping), stopping)
            },
            replay = listOf("stop-before@commit#1"),
        ) { call("cancel") { it.cancel("b1") } }
        assertEquals(emptyList(), database.requests())
    }

    @Test
    fun `a host that hides that it uses the database of the stopped process is told so`() = runTest {
        val report = assertFailsWith<AssertionError> {
            search({
                val desk = BookingDesk(database())
                WrappingHost(OnToolFailure.TellTheModel, kept { desk }::cancel)
            }) { call("chat") { it.chat("Please cancel b1") } }
        }.message.orEmpty()
        assertContains(report, "verifyEffects cannot search: ")
        assertContains(report, "still uses the database of the process that stopped")
    }
}
