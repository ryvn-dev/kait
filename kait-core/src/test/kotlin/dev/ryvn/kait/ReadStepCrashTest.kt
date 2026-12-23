@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A model drafts a letter in a read step, a durable step sends it; the process stops anywhere on the way. */
class ReadStepCrashTest {
    private val drafted = StepKey("draft", 1)
    private val sent = StepKey("send", 1)

    /** The application over one process's store: each draft is another one, as a model's answers are. */
    private class Letters(private val process: CrashTest.Process, private val drafts: MutableList<String>) {
        private val agent = createAgent {
            model = FakeModel { ModelResponse(Message.Assistant("Letter ${drafts.size + 1}").also { drafts += it.text }, Usage(10, 5)) }
        }

        suspend fun write(): String = agent.runScope(process.store, "letter-1") {
            val text = readStep<String>("draft", 1, boundTo = "to Ann") { agent.invoke("Write to Ann").text }
            durableStep<String>("send", 1, boundTo = text) { process.system.act("letter-1", text) }
        }

        /** Goes on, once the other system says that a letter with no known outcome went out; one it has not seen may still arrive. */
        suspend fun comeBack(): String {
            process.store.loadRun("letter-1")?.outcomeUnknown?.singleOrNull()?.let { open ->
                val answer = checkNotNull(process.system.find("letter-1")) { "The letter was handed over and is not known to be sent." }
                process.store.reconcileCompleted("letter-1", open.step, answer)
            }
            return write()
        }
    }

    @Test
    fun `wherever the process stops, the draft that was stored is the one that is sent, and it is sent once`() = runBlocking<Unit> {
        var drafts = mutableListOf<String>()
        var writtenAgain = 0
        val points = CrashTest.atEveryPoint(
            createStore = { clock -> drafts = mutableListOf(); InMemoryExecutionStore(clock = clock) },
            run = { Letters(this, drafts).write() },
            restart = { Letters(this, drafts).comeBack() },
        ) { crash ->
            crash.system.assertNoDuplicateEffects()
            val before = crash.storedBeforeRestart?.stepRecord(drafted)
            val after = crash.storedAfterRestart!!
            if (before == null) {
                // The first draft was lost with its process or never written, and the model is asked again.
                writtenAgain += drafts.size - 1
            } else {
                assertEquals(1, drafts.size, "a stored draft was written again")
                assertEquals(before, after.stepRecord(drafted))
            }
            assertTrue(drafts.size in 1..2, "$drafts")
            when (val end = after.stepRecord(sent)) {
                is StepRecord.Completed -> assertEquals(drafts.last(), crash.system.find("letter-1"))
                is StepRecord.Started -> assertTrue(crash.returnedAfterRestart.isFailure && crash.system.effects.isEmpty(), "$crash")
                else -> error("the letter was left as $end")
            }
        }

        assertTrue(points.any { it.change == StorePoint.StepEnd && it.step == drafted }, "$points")
        assertTrue(points.none { it.change == StorePoint.StepStart && it.step == drafted }, "$points")
        assertTrue(writtenAgain > 0, "no round lost a draft")
    }

    @Test
    fun `no fault makes the write that follows a read step happen twice or go unreported`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { Letters(this, mutableListOf()) },
        ) {
            call("write") { it.write() }
            recover { if (store.loadRun("letter-1") != null) it.comeBack() }
        }
    }
}
