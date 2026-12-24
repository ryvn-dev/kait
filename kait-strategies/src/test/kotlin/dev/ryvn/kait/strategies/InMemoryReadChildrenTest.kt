@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

class InMemoryReadChildrenTest : ReadChildrenCases() {
    private val store = InMemoryExecutionStore()

    override fun openStore(): ExecutionStore = store

    /**
     * The first worker is held where its scope names its configuration, which is before its first step runs, until the
     * second worker has come and gone. Each worker has one branch that never answers, so two workers that both ran
     * branches could each take a branch the other needs, and neither would return.
     */
    @Test
    fun `two workers of one process that begin together - the second is told that the keys step is running and asks no branch`() = runBlocking<Unit> {
        val firstNamesItsConfiguration = CompletableDeferred<Unit>()
        val goOn = CompletableDeferred<Unit>()
        val named = AtomicInteger()
        val slow = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                if (event["kind"] == JsonPrimitive("config.used")) {
                    if (named.incrementAndGet() == 1) {
                        firstNamesItsConfiguration.complete(Unit)
                        goOn.await()
                    } else {
                        goOn.complete(Unit)
                    }
                }
                store.appendRunEvent(runId, eventId, event)
            }
        }
        val agent = createAgent { model = FakeModel.scripted("unused") }
        val asked = CopyOnWriteArrayList<String>()
        suspend fun worker(name: String, answers: List<String>): Result<Map<String, String>> = runCatching {
            agent.runScope(slow, "research-2") {
                readChildren<String>(
                    "ask", 1, "the rates",
                    *listOf("a", "b", "c").map { key -> key to suspend { asked += "$name:$key"; if (key in answers) "answer of $key" else awaitCancellation() } }.toTypedArray(),
                    keep = Keep.first(2), timeout = 5.seconds,
                )
            }
        }

        val (first, second) = coroutineScope {
            val one = async(Dispatchers.Default) { worker("first", listOf("a", "b")) }
            firstNamesItsConfiguration.await()
            val other = async(Dispatchers.Default) { worker("second", listOf("b", "c")) }
            other.join()
            goOn.complete(Unit)
            one.await() to other.await()
        }

        assertEquals(mapOf("a" to "answer of a", "b" to "answer of b"), first.getOrThrow(), "the first worker; the second: $second")
        val told = assertIs<ExecutionConflictException>(second.exceptionOrNull(), "the second worker: $second")
        assertEquals(ExecutionConflictReason.StepRunning, told.reason)
        assertEquals("ask", told.step?.id, "the step the second worker is told about")
        assertEquals(emptyList(), asked.filter { it.startsWith("second:") }, "branches the second worker asked")
    }
}
