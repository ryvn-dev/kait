@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.records

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.UnknownWhy
import dev.ryvn.kait.WriteOutcome
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.core.runScope
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Serializable
data class Receipt(val number: String, val cents: Long)

/**
 * `recordedWrite` and `runScope` of an execution store, without an agent, over every store that keeps runs with leases: what
 * one process recorded, another one over the same storage finds.
 */
abstract class RecordedWritesOnAStore {
    /** The storage of one test, new and empty; [process] opens it again, as another process does. */
    protected abstract fun newStorage(clock: Clock): Storage

    protected fun interface Storage {
        fun process(): ExecutionStore
    }

    private val at: Instant = Instant.parse("2020-01-05T10:00:00Z")
    private val clock = PinnedClock(at)
    private val storage by lazy { newStorage(clock) }
    private val system = CountingSystem()

    private suspend fun refund(
        store: ExecutionStore = storage.process(),
        boundTo: String = "42: 1900 cents",
        runId: String = "refund-42",
        find: (suspend (String) -> String?)? = null,
        write: suspend (String) -> String = { system.act(it, "receipt 7") },
    ): WriteOutcome<String> = store.recordedWrite(runId, "refund", boundTo, find = find, block = write)

    private suspend fun unknown(find: (suspend (String) -> String?)? = null, write: suspend (String) -> String = { throw IOException("reset") }) =
        assertIs<WriteOutcome.Unknown>(refund(find = find, write = write))

    @Test
    fun `a write that is done is not made again, by no process`(): Unit = runBlocking {
        assertEquals(WriteOutcome.Done("receipt 7", repeated = false), refund())
        assertEquals(WriteOutcome.Done("receipt 7", repeated = true), refund())
        assertEquals(WriteOutcome.Done("receipt 7", repeated = true), refund())
        assertEquals(listOf("refund-42:refund@1"), system.effects)
        val stored = assertNotNull(storage.process().loadRun("refund-42"))
        assertEquals(RunStatus.Finished, stored.run.status)
        assertEquals(emptyList(), storage.process().listResumableRuns(10))
    }

    @Test
    fun `an answer of a type of the application comes back as it was`(): Unit = runBlocking {
        val receipt = Receipt("7", 1900)
        val first = storage.process().recordedWrite("refund-42", "refund", "42") { receipt }
        val again = storage.process().recordedWrite<Receipt>("refund-42", "refund", "42") { error("made again") }
        assertEquals(listOf(WriteOutcome.Done(receipt, false), WriteOutcome.Done(receipt, true)), listOf(first, again))
    }

    @Test
    fun `the same ids with other content are refused, whatever the first call came to`(): Unit = runBlocking {
        refund()
        val done = assertIs<WriteOutcome.NotDone>(refund(boundTo = "42: 2900 cents"))
        assertTrue("Write 'refund' of run 'refund-42' was made before with other content" in done.reason, done.reason)
        assertTrue("It is done." in done.reason && "pass a new run id" in done.reason, done.reason)
        assertEquals("This was not done. An earlier request with the same id was for something else.", done.forTheModel)

        refund(runId = "refund-43") { throw IOException("reset") }
        assertTrue("Its outcome is not known." in assertIs<WriteOutcome.NotDone>(refund(runId = "refund-43", boundTo = "other")).reason)
        refund(runId = "refund-44") { throw ToolException("refund", "The order is closed.") }
        assertTrue("Nothing took effect." in assertIs<WriteOutcome.NotDone>(refund(runId = "refund-44", boundTo = "other")).reason)
        assertEquals(1, system.calls.size)
    }

    @Test
    fun `a run that holds other work is refused, and so is a second write in the same run`(): Unit = runBlocking {
        storage.process().runScope("order-42") { durableStep<String>("charge", 1, boundTo = "42") { "charged" } }
        val beside = assertIs<WriteOutcome.NotDone>(refund(runId = "order-42"))
        assertTrue("already holds step 'charge'" in beside.reason && "\"order-42-refund\"" in beside.reason, beside.reason)

        refund()
        val second = storage.process().recordedWrite("refund-42", "letter", "42") { system.act(it) }
        assertTrue("already holds step 'refund'" in assertIs<WriteOutcome.NotDone>(second).reason)
        assertEquals(1, system.calls.size)
    }

    @Test
    fun `a write that says nothing took effect is tried again by the next call, under a new key`(): Unit = runBlocking {
        val refused = refund { throw ToolException("refund", "The bank is closed.") }
        assertEquals(WriteOutcome.NotDone("The bank is closed.", "This was not done: The bank is closed."), refused)
        assertEquals(listOf("refund-42"), storage.process().listResumableRuns(10).map { it.runId })
        assertEquals(WriteOutcome.Done("receipt 7", repeated = false), refund())
        assertEquals(WriteOutcome.Done("receipt 7", repeated = true), refund { error("made again") })
        assertEquals(listOf("refund-42:refund@2"), system.effects)
    }

    @Test
    fun `an unknown outcome says why and since when, and is settled by find`(): Unit = runBlocking {
        val open = unknown()
        assertEquals("refund-42:refund@1", open.key)
        assertEquals(listOf<Any?>(UnknownWhy.NoCheck, at, null), listOf(open.why, open.since, open.leaseUntil))
        assertEquals("It is not known whether this was done.", open.forTheModel)

        clock.advance(Duration.ofHours(1))
        val made: suspend (String) -> String = { system.act(it, "receipt 8") }
        assertEquals(UnknownWhy.NoCheck, unknown(write = made).why)
        assertEquals(UnknownWhy.NothingFound, unknown(find = { null }, write = made).why)
        val failed = unknown(find = { throw IOException("the bank is down") }, write = made)
        assertEquals(UnknownWhy.CheckFailed("The question to the other system failed: the bank is down"), failed.why)
        assertEquals(at, failed.since)

        assertEquals(WriteOutcome.Done("receipt of refund-42:refund@1", repeated = true), refund(find = { "receipt of $it" }, write = made))
        assertEquals(WriteOutcome.Done("receipt of refund-42:refund@1", repeated = true), refund(write = made))
        assertEquals(emptyList(), system.calls)
        assertEquals(RunStatus.Finished, storage.process().loadRun("refund-42")!!.run.status)
    }

    @Test
    fun `a write whose answer was lost is found in the same call`(): Unit = runBlocking {
        system.loseNextAnswer()
        assertEquals(WriteOutcome.Done("receipt 7", repeated = false), refund(find = { system.find(it) }))
        assertEquals(WriteOutcome.Done("receipt 7", repeated = true), refund())
        assertEquals(1, system.effects.size)
    }

    @Test
    fun `a write that a person settled as not made is made by the next call`(): Unit = runBlocking {
        unknown()
        storage.process().reconcileFailed("refund-42", StepKey("refund", 1), "The bank has no such refund.")
        assertEquals(WriteOutcome.Done("receipt 7", repeated = false), refund())
        assertEquals(listOf("refund-42:refund@2"), system.effects)
    }

    @Test
    fun `a call while another worker is at the write says until when to wait`(): Unit = runBlocking {
        val inside = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()
        val first = async { refund { inside.complete(Unit); answer.await() } }
        inside.await()
        val second = unknown(find = { error("asked while the write runs") }, write = { system.act(it) })
        assertEquals(listOf<Any?>(UnknownWhy.StillRunning, at), listOf(second.why, second.since))
        assertNotNull(second.leaseUntil)
        assertIs<WriteOutcome.NotDone>(refund(boundTo = "other"))
        answer.complete("receipt 7")
        assertEquals(WriteOutcome.Done("receipt 7", repeated = false), first.await())
        assertEquals(WriteOutcome.Done("receipt 7", repeated = true), refund())
        assertEquals(emptyList(), system.calls)
    }

    @Test
    fun `a process that stops at any stored change makes the write at most one time`(): Unit = runBlocking {
        val points = CrashTest.atEveryPoint(
            createStore = { newStorage(it).process() },
            run = { store.recordedWrite("refund-42", "refund", "42", find = { system.find(it) }) { system.act(it, "receipt 7") } },
            restart = { store.recordedWrite("refund-42", "refund", "42", find = { system.find(it) }) { system.act(it, "receipt 7") } },
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            val outcome = crash.returnedAfterRestart.getOrThrow()
            if (crash.point.kind == CrashTest.Kind.StopAfter && crash.point.change == StorePoint.StepStart) {
                assertEquals(UnknownWhy.NothingFound, assertIs<WriteOutcome.Unknown>(outcome).why)
                assertEquals(emptyList(), crash.system.effects)
            } else {
                assertEquals("receipt 7", assertIs<WriteOutcome.Done<String>>(outcome).value)
                assertEquals(1, crash.system.effects.size)
            }
        }
        assertTrue(points.map { it.change }.containsAll(listOf(StorePoint.StepStart, StorePoint.StepEnd)), "$points")
    }

    @Test
    fun `a search over a service that only uses recordedWrite finds nothing`(): Unit = runBlocking {
        verifyWrites(createStore = { newStorage(it).process() }, app = { Refunds(store, system) { system.find(it) } }, budget = 40) {
            call("refund") { it.refund("42") }
            recover { it.recover() }
        }
    }

    @Test
    fun `the steps of a run scope go on where the last scope stopped`(): Unit = runBlocking {
        val ran = mutableListOf<String>()
        suspend fun ship(fail: Boolean): String = storage.process().runScope("order-42") {
            val charge = durableStep<String>("charge", 1, boundTo = "42") { "charge 1".also { ran += it } }
            val rate = readStep<Int>("rate", 1, boundTo = "42") { 3.also { ran += "rate" } }
            if (fail) throw IOException("the process stops here")
            durableStep<String>("ship", 1, boundTo = "42") { "$charge, rate $rate, shipped".also { ran += "ship" } }
        }
        assertFailsWith<IOException> { ship(fail = true) }
        assertEquals("charge 1, rate 3, shipped", ship(fail = false))
        assertEquals("charge 1, rate 3, shipped", ship(fail = false))
        assertEquals(listOf("charge 1", "rate", "ship"), ran)

        storage.process().finishRun("order-42")
        assertEquals("charge 1, rate 3, shipped", ship(fail = false))
        val finished = assertFailsWith<ExecutionConflictException> {
            storage.process().runScope("order-42") { durableStep<String>("late", 1, boundTo = "42") { "ran" } }
        }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertTrue(storage.process().loadRun("order-42")!!.steps.all { it is StepRecord.Completed })
    }

    @Test
    fun `one worker at a time is in a run scope`(): Unit = runBlocking {
        val inside = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val first = async { storage.process().runScope("order-42") { inside.complete(Unit); leave.await() } }
        inside.await()
        val refused = assertFailsWith<ExecutionConflictException> { storage.process().runScope("order-42") { } }
        leave.complete(Unit)
        first.await()
        assertEquals(ExecutionConflictReason.StepRunning, refused.reason)
        assertNotNull(refused.leaseUntil)
    }

    @Test
    fun `a step of a run scope on other input is refused`(): Unit = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> {
            storage.process().runScope("order-42") {
                durableStep<String>("charge", 1, boundTo = "42") { "charged" }
                durableStep<String>("charge", 1, boundTo = "43") { "charged again" }
            }
        }
        assertEquals("KAIT-E133", refused.code)
    }
}

/** A service whose one write goes through `recordedWrite`; it reports an outcome it does not know by throwing. */
internal class Refunds(private val store: ExecutionStore, private val system: CountingSystem, private val find: (suspend (String) -> String?)?) {
    suspend fun refund(order: String): String {
        val outcome = store.recordedWrite("refund-$order", "refund", boundTo = order, find = find) { key -> system.act(key, "receipt") }
        return when (outcome) {
            is WriteOutcome.Done -> outcome.value
            is WriteOutcome.NotDone -> throw IOException("not done: ${outcome.reason}")
            is WriteOutcome.Unknown -> throw IOException("not known, because of ${outcome.why}")
        }
    }

    suspend fun recover() {
        store.listResumableRuns(100).forEach { refund(it.runId.removePrefix("refund-")) }
    }
}
