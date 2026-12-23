@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallOutcome.Cancelled
import dev.ryvn.kait.ToolCallOutcome.Completed
import dev.ryvn.kait.ToolCallOutcome.Failed
import dev.ryvn.kait.ToolCallOutcome.Rejected
import dev.ryvn.kait.ToolCallOutcome.Unknown
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class SettlementTest {
    private val ok = ToolResult("call-1", "the room is booked")
    private val error = ToolResult("call-1", "Error: the hotel is full", isError = true)
    private val unknown = error.withOutcome(Unknown)
    private val refused = error.withOutcome(Rejected)
    private val reset = IOException("reset")
    private val full = IllegalStateException("the audit log is full")
    private val limit = LimitExceededException("too many calls")
    private val denied = ToolDeniedException("book", "Not in your city.")
    private val cancelled = CancellationException("the caller left")

    private fun facts(
        handler: HandlerEnd,
        answer: ToolResult? = null,
        failure: Throwable? = null,
        writes: Boolean = true,
        hasStep: Boolean = false,
        reachedMiddleware: Boolean = true,
        refused: Boolean = false,
        expired: Boolean = false,
    ) = CallFacts("r1:0:0", writes, hasStep, reachedMiddleware, handler, answer, failure, refused, expired)

    private class Row(val name: String, val facts: CallFacts, val stored: StoredEnd, val outcome: ToolCallOutcome, val isError: Boolean)

    private fun row(
        name: String,
        facts: CallFacts,
        stored: StoredEnd,
        outcome: ToolCallOutcome,
        isError: Boolean = outcome != Completed,
    ) = Row(name, facts, stored, outcome, isError)

    private fun check(rows: List<Row>) {
        val told = rows.map { row -> settle(row.facts, row.stored).let { "${row.name}: ${it.handler} / ${it.stored} / ${it.outcome}, error ${it.isError}" } }
        val wanted = rows.map { "${it.name}: ${it.facts.handler} / ${it.stored} / ${it.outcome}, error ${it.isError}" }
        assertEquals(wanted.joinToString("\n"), told.joinToString("\n"))
    }

    private suspend fun timedOut(): TimeoutCancellationException =
        assertFailsWith<TimeoutCancellationException> { withTimeout(1.milliseconds) { awaitCancellation() } }

    @Test
    fun `how a write ends`() = runTest {
        val timedOut = timedOut()
        check(
            listOf(
                row("returned", facts(HandlerEnd.Returned, ok, hasStep = true), StoredEnd.Stored, Completed),
                row("said nothing was done", facts(HandlerEnd.FailedNothingDone, error, hasStep = true), StoredEnd.Stored, Failed),
                row("said nothing was done, thrown", facts(HandlerEnd.FailedNothingDone, failure = ToolException("book", "full"), hasStep = true), StoredEnd.Stored, Failed),
                row("its handler refused it", facts(HandlerEnd.Refused, refused, hasStep = true), StoredEnd.Stored, Rejected),
                row("threw anything else", facts(HandlerEnd.OutcomeUnknown, unknown, hasStep = true), StoredEnd.NothingToStore, Unknown),
                row("a middleware's limit cut it off", facts(HandlerEnd.OutcomeUnknown, failure = full, hasStep = true), StoredEnd.NothingToStore, Unknown),
                row("the run's limit cut it off", facts(HandlerEnd.OutcomeUnknown, failure = timedOut, hasStep = true), StoredEnd.NothingToStore, Unknown),
                row("its collector left", facts(HandlerEnd.OutcomeUnknown, failure = cancelled, hasStep = true), StoredEnd.NothingToStore, Unknown),
                row("still running, answered", facts(HandlerEnd.StillRunning, ok, hasStep = true), StoredEnd.NothingToStore, Unknown),
                row("a middleware rewrote its text", facts(HandlerEnd.Returned, ok.withText("ask at the desk"), hasStep = true), StoredEnd.Stored, Completed),
                row("a middleware called it failed", facts(HandlerEnd.Returned, error, hasStep = true), StoredEnd.Stored, Completed),
                row("a middleware threw after it", facts(HandlerEnd.Returned, failure = full, hasStep = true), StoredEnd.Stored, Completed, isError = true),
                row("a middleware threw before it", facts(HandlerEnd.NotCalled, failure = full), StoredEnd.NothingToStore, Failed),
                row("a middleware's limit refused it", facts(HandlerEnd.NotCalled, failure = limit), StoredEnd.NothingToStore, Rejected),
                row("a middleware denied it", facts(HandlerEnd.NotCalled, failure = denied), StoredEnd.NothingToStore, Rejected),
                row("a middleware answered it", facts(HandlerEnd.NotCalled, ok), StoredEnd.NothingToStore, Completed),
                row("the gate refused it", facts(HandlerEnd.NotCalled, refused, reachedMiddleware = false), StoredEnd.NothingToStore, Rejected),
                row(
                    "the gate refused it, thrown",
                    facts(HandlerEnd.NotCalled, failure = full, reachedMiddleware = false, refused = true), StoredEnd.NothingToStore, Rejected,
                ),
            ),
        )
    }

    @Test
    fun `how a write ends whose start or end the store decides`() = runTest {
        val timedOut = timedOut()
        check(
            listOf(
                row("start refused", facts(HandlerEnd.NotCalled, failure = reset), StoredEnd.NothingToStore, Failed),
                row("start stored, answer lost", facts(HandlerEnd.StartMayStand, failure = reset), StoredEnd.NothingToStore, Unknown),
                row("start may stand, answered", facts(HandlerEnd.StartMayStand, ok), StoredEnd.NothingToStore, Unknown),
                row("start arrives after the answer", facts(HandlerEnd.NotCalled, ok), StoredEnd.Stored, Completed),
                row("end refused", facts(HandlerEnd.Returned, failure = reset, hasStep = true), StoredEnd.Lost, Unknown),
                row("definite failure refused", facts(HandlerEnd.FailedNothingDone, failure = reset, hasStep = true), StoredEnd.Lost, Unknown),
                row("the run's limit ended first", facts(HandlerEnd.Returned, failure = timedOut, hasStep = true), StoredEnd.Lost, Unknown),
                row("only the record refused the end", facts(HandlerEnd.Returned, failure = reset, hasStep = true), StoredEnd.Stored, Completed, isError = true),
                row("end refused, without a step", facts(HandlerEnd.Returned, failure = reset), StoredEnd.Lost, Unknown),
                row("cancelled after its end was stored", facts(HandlerEnd.Returned, failure = cancelled, hasStep = true), StoredEnd.Stored, Completed, isError = true),
                row("cancelled after it returned, stored nowhere", facts(HandlerEnd.Returned, failure = cancelled), StoredEnd.NoStore, Unknown),
                row("returned, no store", facts(HandlerEnd.Returned, ok), StoredEnd.NoStore, Completed),
            ),
        )
    }

    @Test
    fun `how a read ends`() = runTest {
        val timedOut = timedOut()
        fun read(
            handler: HandlerEnd,
            answer: ToolResult? = null,
            failure: Throwable? = null,
            hasStep: Boolean = false,
        ) = facts(handler, answer, failure, writes = false, hasStep = hasStep)
        check(
            listOf(
                row("returned", read(HandlerEnd.Returned, ok), StoredEnd.Stored, Completed),
                row("failed", read(HandlerEnd.FailedNothingDone, error), StoredEnd.Stored, Failed),
                row("failed, recovered by a middleware", read(HandlerEnd.FailedNothingDone, ok), StoredEnd.Stored, Completed),
                row("marked failed by a middleware", read(HandlerEnd.Returned, error), StoredEnd.Stored, Failed),
                row("its handler refused it", read(HandlerEnd.Refused, refused), StoredEnd.Stored, Rejected),
                row("its handler refused it, thrown", read(HandlerEnd.Refused, failure = denied), StoredEnd.Stored, Rejected),
                row("the run's limit cut it off", read(HandlerEnd.Cancelled, failure = timedOut), StoredEnd.NothingToStore, Cancelled),
                row("cancelled in a middleware after it", read(HandlerEnd.Returned, failure = cancelled), StoredEnd.NothingToStore, Cancelled),
                row("a middleware answered it", read(HandlerEnd.NotCalled, ok), StoredEnd.Stored, Completed),
                row("still running, answered", read(HandlerEnd.StillRunning, ok), StoredEnd.Stored, Completed),
                row("still running, a middleware threw", read(HandlerEnd.StillRunning, failure = full), StoredEnd.Stored, Failed),
                row("the record refused its end", read(HandlerEnd.Returned, failure = reset), StoredEnd.Lost, Failed),
                row("a limit refused it after it returned", read(HandlerEnd.Returned, failure = limit), StoredEnd.Stored, Failed),
                row("a middleware denied it after it returned", read(HandlerEnd.Returned, failure = denied), StoredEnd.Stored, Failed),
                row("a middleware answered with a refusal after it returned", read(HandlerEnd.Returned, refused), StoredEnd.Stored, Failed),
                row("after approval, its step refused the end", read(HandlerEnd.Returned, failure = reset, hasStep = true), StoredEnd.Lost, Unknown),
                row("after approval, failed and then another exception", read(HandlerEnd.FailedNothingDone, failure = full, hasStep = true), StoredEnd.Stored, Failed),
                row("after approval, its start may stand", read(HandlerEnd.StartMayStand, failure = reset), StoredEnd.NothingToStore, Unknown),
                row("it ran a write whose outcome is unknown", read(HandlerEnd.OutcomeUnknown, unknown), StoredEnd.NothingToStore, Unknown),
            ),
        )
    }

    @Test
    fun `how a call that asks a person ends`() {
        val expired = ExecutionConflictException("r1", ExecutionConflictReason.ApprovalExpired)
        check(
            listOf(
                row("denied", facts(HandlerEnd.NotCalled, refused, reachedMiddleware = false), StoredEnd.Stored, Rejected),
                row("expired before the turn resumed", facts(HandlerEnd.NotCalled, refused, reachedMiddleware = false), StoredEnd.NothingToStore, Rejected),
                row("expired while a middleware held it", facts(HandlerEnd.NotCalled, failure = expired, expired = true), StoredEnd.NothingToStore, Rejected),
                row("another approval expired inside its handler", facts(HandlerEnd.OutcomeUnknown, failure = expired), StoredEnd.NothingToStore, Unknown),
            ),
        )
        assertEquals(approvalExpiredText(null), settle(facts(HandlerEnd.NotCalled, failure = expired, expired = true), StoredEnd.NothingToStore).text)
    }

    @Test
    fun `how a call to a child agent ends`() {
        check(
            listOf(
                row("the child returned", facts(HandlerEnd.Returned, ok), StoredEnd.Stored, Completed),
                row("it failed with nothing written", facts(HandlerEnd.FailedNothingDone, error), StoredEnd.Stored, Failed),
                row("it failed after a write landed", facts(HandlerEnd.OutcomeUnknown, unknown), StoredEnd.Stored, Unknown),
                row("a middleware answered it on resume", facts(HandlerEnd.NotCalled, ok), StoredEnd.Stored, Completed),
            ),
        )
    }

    @Test
    fun `how a call that is cancelled or fails before its handler ends`() {
        check(
            listOf(true, false).flatMap { writes ->
                listOf(
                    row("cancelled, write $writes", facts(HandlerEnd.NotCalled, failure = cancelled, writes = writes), StoredEnd.NothingToStore, Cancelled),
                    row(
                        "a middleware's own write is unknown, write $writes",
                        facts(HandlerEnd.NotCalled, failure = UnknownToolOutcomeException("pay", "key-1"), writes = writes), StoredEnd.NothingToStore, Unknown,
                    ),
                )
            },
        )
    }

    @Test
    fun `the text and the failure are the answer's or what was thrown`() {
        val answered = settle(facts(HandlerEnd.Returned, ok, hasStep = true), StoredEnd.Stored)
        assertEquals(ok.text to null, answered.text to answered.failure)

        val thrown = settle(facts(HandlerEnd.Returned, failure = full, hasStep = true), StoredEnd.Stored)
        assertEquals("Error: the audit log is full" to full, thrown.text to thrown.failure)
        assertEquals("Error: IOException", settle(facts(HandlerEnd.NotCalled, failure = IOException()), StoredEnd.NoStore).text)
    }

    @Test
    fun `what fails after a call is settled changes its error flag and text and no outcome`() {
        for (outcome in listOf(ok, refused, error).map { settle(facts(HandlerEnd.NotCalled, it), StoredEnd.NothingToStore) }) {
            val stopped = outcome.failed(reset)
            assertEquals(listOf(outcome.outcome, true, "Error: reset", reset), listOf(stopped.outcome, stopped.isError, stopped.text, stopped.failure))
            assertEquals(outcome.hears - Reader.Model, stopped.hears)
            assertSame(stopped, stopped.failed(full))
        }
    }

    @Test
    fun `the first failure holds the later ones, unless only a later one is fatal`() {
        val first = IOException("first")
        val later = IOException("later")
        val fatal = OutOfMemoryError("fatal")
        assertSame(later, firstFailure(null, later))
        assertSame(first, firstFailure(first, first))
        assertEquals(emptyList(), first.suppressed.toList())
        assertSame(first, firstFailure(first, later))
        assertSame(fatal, firstFailure(first, fatal))
        assertEquals(listOf<Throwable>(later) to listOf<Throwable>(first), first.suppressed.toList() to fatal.suppressed.toList())
    }

    @Test
    fun `only a call whose handler never ran and that did not fail was answered in its place`() {
        val expected = setOf(HandlerEnd.NotCalled, HandlerEnd.StartMayStand)
        for (handler in HandlerEnd.entries) {
            assertEquals(handler in expected, settle(facts(handler, ok), StoredEnd.NoStore).answeredWithoutHandler, "$handler")
            assertFalse(settle(facts(handler, failure = full), StoredEnd.NoStore).answeredWithoutHandler, "$handler")
        }
    }

    @Test
    fun `who hears of a call that is over`() = runTest {
        val everyone = setOf(Reader.Stream, Reader.Listener, Reader.Model)
        fun hears(facts: CallFacts) = settle(facts, StoredEnd.NoStore).hears
        assertEquals(everyone, hears(facts(HandlerEnd.Returned, ok)))
        assertEquals(everyone - Reader.Listener, hears(facts(HandlerEnd.NotCalled, refused, reachedMiddleware = false)))
        assertEquals(everyone - Reader.Model, hears(facts(HandlerEnd.Returned, failure = full)))
        assertEquals(everyone - Reader.Model, hears(facts(HandlerEnd.OutcomeUnknown, failure = cancelled)))
        assertEquals(everyone - Reader.Model, hears(facts(HandlerEnd.Cancelled, failure = timedOut(), writes = false)))
        assertEquals(setOf(Reader.Stream), hears(facts(HandlerEnd.Cancelled, failure = cancelled, writes = false)))
        assertTrue(assertFailsWith<IllegalArgumentException> { facts(HandlerEnd.Returned) }.message!!.contains("an answer or a failure"))
    }
}
