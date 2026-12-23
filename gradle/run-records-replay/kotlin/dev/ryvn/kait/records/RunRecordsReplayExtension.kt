@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.records

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunRecords
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.extension.AfterEachCallback
import org.junit.jupiter.api.extension.AfterTestExecutionCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Reads back, once each test method ended, the record of every run the runtime recorded in it, and fails the test when
 * one does not replay (KAIT-E228): whatever a run went through, what the runtime wrote of it stays readable. A store the
 * test broke answers with an error of its own and is passed over; one that does not answer at all fails the test. JUnit
 * finds the extension by itself in every module whose tests include this folder.
 */
class RunRecordsReplayExtension : AfterTestExecutionCallback, AfterEachCallback {
    init {
        // kait-core's test seam is internal, and other modules' tests read the records of their stores through it too.
        val opened: (RunRecords, String) -> Unit = { store, runId -> recorded += store to runId }
        Class.forName("dev.ryvn.kait.core.RunRecorder").getField("opened").set(null, opened)
    }

    override fun afterTestExecution(context: ExtensionContext) {
        val unreadable = recorded.mapNotNull { (store, runId) -> unreadable(store, runId) }
        if (unreadable.isNotEmpty()) throw AssertionError("The test left run records that cannot be read back:\n" + unreadable.joinToString("\n"))
    }

    override fun afterEach(context: ExtensionContext) {
        recorded.clear()
        advance = {}
    }

    companion object {
        /** The runs recorded since the last test ended. Tests of one JVM run one at a time. */
        internal val recorded = CopyOnWriteArraySet<Pair<RunRecords, String>>()

        /** Runs what a store dispatched on a virtual clock, which stands still once its test ended; set by a test with such a store. */
        @Volatile
        internal var advance: () -> Unit = {}

        /** Why the record of [runId] in [store] does not replay; null when it does, or when the store fails to read it. */
        internal fun unreadable(store: RunRecords, runId: String): String? {
            var problem: String? = null
            val reading = thread(isDaemon = true) {
                problem = try {
                    runBlocking { store.runRecord(runId) }
                    null
                } catch (e: KaitConfigurationException) {
                    e.message.takeIf { e.code == "KAIT-E228" }
                } catch (_: Throwable) {
                    null
                }
            }
            val started = TimeSource.Monotonic.markNow()
            while (reading.isAlive) {
                if (started.elapsedNow() > 30.seconds) {
                    return "The store did not answer for run '$runId'. If it runs on a virtual clock, set RunRecordsReplayExtension.advance to run it."
                }
                advance()
                reading.join(5)
            }
            return problem
        }
    }
}
