@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CrashTestTest {
    private suspend fun CrashTest.Process.start(): Turn = bookingAgent(store, system).start("Book", runId = "r1", owner = null)

    private suspend fun CrashTest.Process.resumeOrStart(): Turn =
        if (store.loadRun("r1") == null) start() else bookingAgent(store, system).resume("r1", owner = null)

    /** Settles a write left started by what the outside system says, as an application does, and goes on. */
    private suspend fun CrashTest.Process.recover(): Turn {
        while (true) {
            try {
                return resumeOrStart()
            } catch (e: ExecutionConflictException) {
                val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown } ?: throw e
                val room = if (step.id.endsWith(":0")) "room-101" else "room-102"
                val answer = system.find(room)
                if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not booked")
            }
        }
    }

    @Test
    fun `each room is booked once wherever the process stops or the store refuses`() = runTest {
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { start() },
            restart = { recover() },
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            assertEquals(RunStatus.Finished, crash.storedAfterRestart!!.run.status)
            if (crash.point.kind != CrashTest.Kind.Refuse) assertIs<ProcessStopped>(crash.returnedBeforeRestart.exceptionOrNull())
            if (crash.storedBeforeRestart?.run?.status == RunStatus.Finished) {
                val again = assertIs<ExecutionConflictException>(crash.returnedAfterRestart.exceptionOrNull())
                assertEquals(ExecutionConflictReason.RunFinished, again.reason)
            } else {
                assertEquals("Booked both.", assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow()).result.text)
            }
        }

        val changes = points.filter { it.kind == CrashTest.Kind.StopBefore }.map { it.change }
        assertEquals(points.size, 3 * changes.size)
        assertEquals(2, changes.count { it == StorePoint.StepEnd })
        assertEquals(1, changes.count { it == StorePoint.RunFinish })
        assertTrue(StorePoint.RunEvent !in changes)
    }

    @Test
    fun `the named crashes leave what they say`() = runTest {
        val seen = mutableSetOf<String>()
        CrashTest.atEveryPoint(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            run = { start() },
            restart = { resumeOrStart() },
        ) { crash ->
            val firstWrite = crash.storedBeforeRestart?.steps?.firstOrNull()
            val secondCall = crash.point.step?.id == "tool-call:0:1"
            val after = crash.returnedAfterRestart
            when (crash.point.kind to crash.point.change) {
                CrashTest.Kind.StopBefore to StorePoint.StepStart -> if (secondCall) {
                    seen += "between two calls"
                    assertIs<StepRecord.Completed>(firstWrite)
                    assertEquals(1, crash.storedBeforeRestart!!.steps.size)
                    assertIs<Turn.Completed>(after.getOrThrow())
                    assertEquals(listOf("room-101", "room-102"), crash.system.effects)
                }
                CrashTest.Kind.StopAfter to StorePoint.StepStart -> if (!secondCall) {
                    seen += "started and never run"
                    crash.system.assertEffects("room-101", 0)
                    assertUnknown(after)
                }
                CrashTest.Kind.StopBefore to StorePoint.StepEnd, CrashTest.Kind.Refuse to StorePoint.StepEnd -> if (!secondCall) {
                    seen += "${crash.point.kind} end"
                    assertIs<StepRecord.Started>(firstWrite)
                    crash.system.assertEffects("room-101", 1)
                    crash.system.assertEffects("room-102", 0)
                    assertUnknown(after)
                }
                CrashTest.Kind.Refuse to StorePoint.RunFinish -> {
                    seen += "finish refused"
                    assertEquals(RunStatus.Running, crash.storedBeforeRestart!!.run.status)
                    assertIs<ExecutionConflictException>(crash.returnedBeforeRestart.exceptionOrNull())
                    assertIs<Turn.Completed>(after.getOrThrow())
                }
                CrashTest.Kind.StopAfter to StorePoint.RunFinish -> {
                    seen += "same run id after the finish"
                    assertEquals(ExecutionConflictReason.RunFinished, assertIs<ExecutionConflictException>(after.exceptionOrNull()).reason)
                    assertEquals(listOf("room-101", "room-102"), crash.system.effects)
                }
                CrashTest.Kind.StopBefore to StorePoint.RunSave -> if (crash.point.number == 1) assertNull(crash.storedBeforeRestart)
            }
        }

        assertEquals(
            setOf("between two calls", "started and never run", "StopBefore end", "Refuse end", "finish refused", "same run id after the finish"),
            seen,
        )
    }

    private fun assertUnknown(result: Result<Turn>) {
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, assertIs<ExecutionConflictException>(result.exceptionOrNull()).reason)
    }

    @Test
    fun `an application that repeats an unknown write is caught, and the failure names the point`() = runTest {
        val caught = assertFailsWith<AssertionError> {
            CrashTest.atEveryPoint(
                createStore = { clock -> InMemoryExecutionStore(clock = clock) },
                run = { start() },
                restart = {
                    try {
                        resumeOrStart()
                    } catch (e: ExecutionConflictException) {
                        store.reconcileFailed("r1", e.step ?: throw e, "not looked up")
                        bookingAgent(store, system).start("Book", runId = "r2", owner = null)
                    }
                },
            ) { crash -> crash.system.assertNoDuplicateEffects() }
        }

        val text = caught.message.orEmpty()
        assertTrue("the process stopped before StepEnd of step 'tool-call:0:0' was stored" in text, text)
        assertTrue("\"room-101\" has 2" in text && "before the restart: stopped, stored Running with steps [tool-call:0:0 Started]" in text, text)
    }

    @Test
    fun `a check that throws, or an assertion inside a process, ends the test and names the point`() = runTest {
        val threw = assertFailsWith<AssertionError> {
            CrashTest.atEveryPoint({ InMemoryExecutionStore(clock = it) }, { start() }, { resumeOrStart() }) { crash ->
                assertEquals("Booked both.", assertIs<Turn.Completed>(crash.returnedAfterRestart.getOrThrow()).result.text)
            }
        }
        assertIs<ExecutionConflictException>(threw.cause)
        assertTrue("StopAfter" !in threw.message.orEmpty() && "of step 'tool-call:0:0'" in threw.message.orEmpty(), threw.message)

        val inside = assertFailsWith<AssertionError> {
            CrashTest.atEveryPoint<Turn>(
                { InMemoryExecutionStore(clock = it) },
                { start() },
                { resumeOrStart().also { assertIs<Turn.AwaitingApproval>(it) } },
            ) { }
        }
        assertTrue("after a restart when the process stopped before RunSave" in inside.message.orEmpty(), inside.message)
    }

    @Test
    fun `a scenario that shows nothing fails instead of passing`() = runTest {
        val elsewhere = InMemoryExecutionStore()
        val unused = assertFailsWith<AssertionError> {
            CrashTest.atEveryPoint({ InMemoryExecutionStore(clock = it) }, { bookingAgent(elsewhere, system).start("Book", runId = "r1", owner = null) }, { }) { }
        }
        assertTrue("executionStore = store" in unused.message.orEmpty(), unused.message)

        val shared = InMemoryExecutionStore()
        val notEmpty = assertFailsWith<AssertionError> { CrashTest.atEveryPoint({ shared }, { start() }, { resumeOrStart() }) { } }
        assertTrue("already holds run 'r1'" in notEmpty.message.orEmpty(), notEmpty.message)

        val broken = assertFailsWith<AssertionError> { CrashTest.atEveryPoint({ InMemoryExecutionStore(clock = it) }, { error("no model") }, { }) { } }
        assertTrue("without any crash" in broken.message.orEmpty() && "no model" in broken.message.orEmpty(), broken.message)

        var rounds = 0
        val changing = assertFailsWith<AssertionError> {
            CrashTest.atEveryPoint(
                createStore = { InMemoryExecutionStore(clock = it) },
                run = {
                    val status = if (rounds++ == 0) RunStatus.Running else RunStatus.Finished
                    store.saveRun("r1", status, JsonPrimitive("x"), 0)
                },
                restart = { 0L },
            ) { }
        }
        assertTrue("does not make the same changes" in changing.message.orEmpty(), changing.message)
    }
}
