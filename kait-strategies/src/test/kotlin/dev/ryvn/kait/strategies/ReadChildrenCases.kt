@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.strategies

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ReadStepFailedException
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.records.RunRecordsReplayExtension
import dev.ryvn.kait.runScope
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** What `readChildren` does over one execution store; each store kind runs every case. */
abstract class ReadChildrenCases {
    @Serializable
    class Query(val q: String)

    @Serializable
    data class Verdict(val ok: Boolean, val why: String)

    class NoSerializer(val text: String)

    interface Shape

    @Serializable
    class Draft(val text: String, @Transient val note: String = "")

    /** A handle on the one storage of the test, as a process of its own would open. */
    protected abstract fun openStore(): ExecutionStore

    /**
     * A handle whose blocking calls run on [dispatcher]. A test that owns the clock passes its own dispatcher, so a call
     * to the store is work on the test's thread and the clock stands still until it has returned.
     */
    protected open fun openStore(dispatcher: CoroutineDispatcher): ExecutionStore = openStore()

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val agent = createAgent { model = FakeModel.scripted("unused") }
    private val runId = "research-1"
    private val never = CompletableDeferred<Unit>()
    private val asked = ConcurrentHashMap<String, AtomicInteger>()
    private val ended = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun prepare() {
        prepareStorage()
    }

    @AfterEach
    fun dispose() {
        never.cancel()
        disposeStorage()
    }

    private suspend fun <T> scope(store: ExecutionStore, block: suspend KaitRunScope<Unit>.() -> T): T = agent.runScope(store, runId, block = block)

    /** A branch that counts each time it is asked, waits for [gate], notes that it ended, and answers "answer of <key>". */
    private fun child(key: String, gate: CompletableDeferred<Unit>? = null, fails: Throwable? = null): Pair<String, suspend () -> String> = key to {
        asked.getOrPut(key) { AtomicInteger() }.incrementAndGet()
        try {
            gate?.await()
            if (fails != null) throw fails
            "answer of $key"
        } finally {
            ended += key
        }
    }

    private fun askedTimes(): Map<String, Int> = asked.mapValues { it.value.get() }.toSortedMap()

    private suspend fun row(store: ExecutionStore, step: String): StepRecord? = store.loadRun(runId)?.stepRecord(StepKey(step, 1))

    private val open: CompletableDeferred<Unit> get() = CompletableDeferred(Unit)

    /**
     * The dispatcher of a test that owns the clock: the one thread of `runTest`, where the timeout of `readChildren` comes
     * only when every branch has answered or waits, however long the store took.
     */
    private fun TestScope.ownClock(): CoroutineDispatcher =
        StandardTestDispatcher(testScheduler).also { RunRecordsReplayExtension.advance = testScheduler::runCurrent }

    @Test
    fun `all - every answer is returned in the order of the arguments, and each has a row`() = runBlocking<Unit> {
        val store = openStore()
        val last = CompletableDeferred<Unit>()

        val kept = scope(store) {
            readChildren<String>("ask", 1, "the rates", child("c"), child("a", last), "b" to { last.complete(Unit); "answer of b" })
        }

        assertEquals(listOf("c" to "answer of c", "a" to "answer of a", "b" to "answer of b"), kept.toList())
        for (key in listOf("a", "b", "c")) assertIs<StepRecord.Completed>(row(store, "ask/$key"), "row of $key")
        assertIs<StepRecord.Completed>(row(store, "ask"))
    }

    @Test
    fun `all - the first failure is thrown after the other branches were cancelled and have ended`() = runBlocking<Unit> {
        val store = openStore()

        val failure = assertFailsWith<IOException> {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b", fails = IOException("no line")), child("c", never)) }
        }

        assertEquals("no line", failure.message)
        assertEquals(setOf("a", "b", "c"), ended.toSet(), "every branch had ended when the call threw")
        assertNull(row(store, "ask"))
    }

    @Test
    fun `all - the timeout throws E103, names the branches still running and stores no join`() = runTest {
        val store = openStore(ownClock())

        val timedOut = assertFailsWith<KaitTimeoutException> {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a"), child("b", never), child("c", never), timeout = 150.milliseconds) }
        }

        assertEquals("KAIT-E103", timedOut.code)
        assertTrue("'b', 'c'" in timedOut.message.orEmpty(), timedOut.message)
        assertEquals(
            "KAIT-E103: readChildren 'ask' timed out after 150ms. Branches 'b', 'c' were still running. Raise the timeout argument of " +
                "readChildren, or pass Keep.atLeast(n) to go on with the answers there are.",
            timedOut.message,
        )
        assertEquals(setOf("a", "b", "c"), ended.toSet())
        assertIs<StepRecord.Completed>(row(store, "ask/a"), "the answer that arrived is kept for the next entry")
        assertNull(row(store, "ask"))
    }

    @Test
    fun `first n - the first n to end are returned and the rest are cancelled`() = runBlocking<Unit> {
        val store = openStore()

        val kept = scope(store) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b"), child("c"), keep = Keep.first(2)) }

        assertEquals(mapOf("b" to "answer of b", "c" to "answer of c"), kept)
        assertNull(row(store, "ask/a"), "a cancelled branch stores nothing")
    }

    @Test
    fun `first n - failures are passed over until fewer than n can still end, then one is thrown with the other suppressed`() = runBlocking<Unit> {
        val store = openStore()
        val kept = scope(store) {
            readChildren<String>("one", 1, "the rates", child("a", fails = IOException("a")), child("b"), child("c", never), keep = Keep.first(1))
        }
        val failure = assertFailsWith<IOException> {
            scope(store) {
                readChildren<String>(
                    "two", 1, "the rates",
                    child("a", fails = IOException("first")), child("b", fails = IOException("second")), child("c", never),
                    keep = Keep.first(2),
                )
            }
        }

        assertEquals(mapOf("b" to "answer of b"), kept)
        val suppressed = generateSequence<Throwable>(failure) { it.cause }.flatMap { it.suppressed.asSequence() }.map { it.message }.toSet()
        assertEquals(setOf("first", "second"), setOf(failure.message) + suppressed, "the failure that reached the call first is thrown, the other is suppressed into it")
        assertEquals(1, suppressed.size)
        assertNull(row(store, "two"))
    }

    @Test
    fun `first n - the timeout throws E103`() = runBlocking<Unit> {
        val store = openStore()

        assertFailsWith<KaitTimeoutException> {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a"), child("b", never), keep = Keep.first(2), timeout = 150.milliseconds) }
        }

        assertNull(row(store, "ask"))
    }

    @Test
    fun `at least n - every answer there is once all branches ended`() = runBlocking<Unit> {
        val store = openStore()

        val kept = scope(store) {
            readChildren<String>("ask", 1, "the rates", child("a"), child("b", fails = IOException("b")), child("c"), keep = Keep.atLeast(2))
        }

        assertEquals(mapOf("a" to "answer of a", "c" to "answer of c"), kept)
    }

    @Test
    fun `at least n - what there is at the timeout when there are n, and E103 when there are fewer`() = runTest {
        val store = openStore(ownClock())

        val kept = scope(store) {
            readChildren<String>("enough", 1, "the rates", child("a"), child("b", never), child("c"), keep = Keep.atLeast(2), timeout = 150.milliseconds)
        }
        assertFailsWith<KaitTimeoutException> {
            scope(store) {
                readChildren<String>("few", 1, "the rates", child("a"), child("b", never), child("c", never), keep = Keep.atLeast(2), timeout = 150.milliseconds)
            }
        }

        assertEquals(mapOf("a" to "answer of a", "c" to "answer of c"), kept)
        assertNull(row(store, "few"))
    }

    @Test
    fun `losers have ended before it returns`() = runBlocking<Unit> {
        val store = openStore()
        val order = CopyOnWriteArrayList<String>()
        val loser: Pair<String, suspend () -> String> = "slow" to {
            try {
                never.await()
                "never"
            } finally {
                withContext(NonCancellable) { delay(200.milliseconds) }
                order += "the loser's last line"
            }
        }

        scope(store) {
            readChildren<String>("ask", 1, "the rates", child("a"), loser, child("b"), keep = Keep.first(2))
            order += "the caller's next line"
        }

        assertEquals(listOf("the loser's last line", "the caller's next line"), order.toList())
    }

    @Test
    fun `a branch whose agent has a write tool, and one whose nested agent writes - E146, no handler ran, nothing stored for the join`() = runBlocking<Unit> {
        val store = openStore()
        val handlerRuns = AtomicInteger()
        fun writer() = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("log", buildJsonObject { put("q", "rates") }), FakeStep.reply("logged"))
            tools {
                writeTool<Query>("log", "Logs the query.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { query, _ -> "log:${query.q}" }) { _, _, _ ->
                    handlerRuns.incrementAndGet()
                    "ok"
                }
            }
        }
        val direct = writer()
        val inner = writer()
        val outer = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("ask_inner", buildJsonObject { put("q", "rates") }), FakeStep.reply("asked"))
            tools { readTool<Query>("ask_inner", "Asks another agent.") { _ -> inner.invoke("log it").text } }
        }

        val refusedDirect = assertFailsWith<KaitConfigurationException> {
            scope(store) {
                readChildren<String>("direct", 1, "the rates", child("a", never), "w" to { direct.invoke("log it").text }, child("c", never), keep = Keep.first(1))
            }
        }
        val refusedNested = assertFailsWith<KaitConfigurationException> {
            scope(store) { readChildren<String>("nested", 1, "the rates", child("a", never), "w" to { outer.invoke("ask").text }, keep = Keep.atLeast(1)) }
        }

        assertEquals("KAIT-E146", refusedDirect.code)
        assertEquals("KAIT-E146", refusedNested.code)
        assertEquals(0, handlerRuns.get())
        assertNull(row(store, "direct"))
        assertNull(row(store, "nested"))
    }

    @Test
    fun `stopped after one branch row - the next entry does not ask that branch again`() = runBlocking<Unit> {
        val store = openStore()
        val entry = async(Dispatchers.Default, CoroutineStart.DEFAULT) {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a"), child("b", never), child("c", never)) }
        }
        withTimeout(10.seconds) { while (row(store, "ask/a") == null) delay(10.milliseconds) }
        entry.cancelAndJoin()

        val kept = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a"), child("b"), child("c")) }

        assertEquals(listOf("a", "b", "c"), kept.keys.toList())
        assertEquals(mapOf("a" to 1, "b" to 2, "c" to 2), askedTimes())
    }

    @Test
    fun `stopped after n rows and before the join row - the next entry keeps the stored answers whatever the timing is now`() = runBlocking<Unit> {
        val store = openStore()
        val refusesJoin = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                if (step.id == "ask") throw IOException("the process stops here") else store.completeStep(runId, step, result, expectedVersion)
        }

        assertFailsWith<ReadStepNotStoredException> {
            scope(refusesJoin) { readChildren<String>("ask", 1, "the rates", child("a"), child("b"), child("c", never), keep = Keep.first(2)) }
        }
        assertNull(row(store, "ask"))
        val kept = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b", never), child("c"), keep = Keep.first(2)) }

        assertEquals(mapOf("a" to "answer of a", "b" to "answer of b"), kept)
        assertEquals(mapOf("a" to 1, "b" to 1, "c" to 1), askedTimes(), "the stored branches were not asked again")
        assertNull(row(store, "ask/c"), "the branch that was not needed stored nothing")
    }

    @Test
    fun `stopped after the join row - the next entry returns the same answers and asks nobody`() = runBlocking<Unit> {
        val first = scope(openStore()) { readChildren<Verdict>("ask", 1, "the rates", "a" to { Verdict(true, "low") }, "b" to { Verdict(false, "high") }) }

        val second = scope(openStore()) { readChildren<Verdict>("ask", 1, "the rates", "a" to { error("asked again") }, "b" to { error("asked again") }) }

        assertEquals(first, second)
        assertEquals(listOf(Verdict(true, "low"), Verdict(false, "high")), second.values.toList())
    }

    @Test
    fun `winners do not change on a second entry when the timing does`() = runBlocking<Unit> {
        val first = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a"), child("b"), child("c", never), keep = Keep.first(2)) }

        val second = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b"), child("c"), keep = Keep.first(2)) }

        assertEquals(mapOf("a" to "answer of a", "b" to "answer of b"), first)
        assertEquals(first, second)
        assertEquals(mapOf("a" to 1, "b" to 1, "c" to 1), askedTimes(), "the second entry asked nobody")
    }

    @Test
    fun `the same id for another question is refused with E133 and asks nobody`() = runBlocking<Unit> {
        scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a"), child("b")) }

        val refused = assertFailsWith<KaitConfigurationException> {
            scope(openStore()) { readChildren<String>("ask", 1, "the fees", child("a"), child("b")) }
        }

        assertEquals("KAIT-E133", refused.code)
        assertEquals(mapOf("a" to 1, "b" to 1), askedTimes())
    }

    @Test
    fun `duplicate key, key with a slash, blank key, no branch, n out of range, seventeen branches - refused before any branch is asked`() = runBlocking<Unit> {
        val store = openStore()
        suspend fun refused(keep: Keep = Keep.All, vararg children: Pair<String, suspend () -> String>): String {
            val refusal = assertFailsWith<KaitConfigurationException> { scope(store) { readChildren<String>("ask", 1, "the rates", *children, keep = keep) } }
            assertEquals("KAIT-E239", refusal.code)
            return refusal.message.orEmpty()
        }

        assertTrue("'a' is the key of two" in refused(Keep.All, child("a"), child("b"), child("a")))
        assertTrue("'a/b'" in refused(Keep.All, child("a/b")))
        assertTrue("blank" in refused(Keep.All, child(" ")))
        assertTrue("no branches" in refused())
        assertTrue("Keep.first(0)" in refused(Keep.first(0), child("a")))
        assertTrue("Keep.first(3)" in refused(Keep.first(3), child("a"), child("b")))
        assertTrue("Keep.atLeast(3)" in refused(Keep.atLeast(3), child("a"), child("b")))
        assertTrue("17 branches" in refused(Keep.All, *(1..17).map { child("k$it") }.toTypedArray()))
        assertEquals(emptyMap(), askedTimes())
        assertNull(store.loadRun(runId)?.steps?.takeIf { it.isNotEmpty() }, "nothing was stored")
    }

    @Test
    fun `an answer type without a serializer is refused with E239 before any branch is asked`() = runBlocking<Unit> {
        val refusal = assertFailsWith<KaitConfigurationException> {
            scope(openStore()) { readChildren<NoSerializer>("ask", 1, "the rates", "a" to { asked.getOrPut("a") { AtomicInteger() }.incrementAndGet(); NoSerializer("x") }) }
        }

        assertEquals("KAIT-E239", refusal.code)
        assertTrue("NoSerializer" in refusal.message.orEmpty(), refusal.message)
        assertEquals(emptyMap(), askedTimes())
    }

    @Test
    fun `an answer type that holds an interface is refused with E239 before any branch is asked`() = runBlocking<Unit> {
        val refusal = assertFailsWith<KaitConfigurationException> {
            scope(openStore()) { readChildren<List<Shape>>("ask", 1, "the rates", "a" to { asked.getOrPut("a") { AtomicInteger() }.incrementAndGet(); emptyList() }) }
        }

        assertEquals("KAIT-E239", refusal.code)
        assertTrue("interface or an open class" in refusal.message.orEmpty(), refusal.message)
        assertEquals(emptyMap(), askedTimes())
    }

    @Test
    fun `an answer its serializer cannot encode fails that branch for good with E132`() = runBlocking<Unit> {
        val store = openStore()

        val unencodable = assertFailsWith<KaitConfigurationException> {
            scope(store) { readChildren<Double>("ask", 1, "the rates", "a" to { 1.5 }, "b" to { Double.NaN }) }
        }

        assertEquals("KAIT-E132", unencodable.code)
        assertIs<StepRecord.Failed>(row(store, "ask/b"))
        assertNull(row(store, "ask"))
    }

    @Test
    fun `the first entry returns what the store holds, so a field that is not stored is not returned`() = runBlocking<Unit> {
        val first = scope(openStore()) { readChildren<Draft>("ask", 1, "the rates", "a" to { Draft("text", note = "only in memory") }) }
        val second = scope(openStore()) { readChildren<Draft>("ask", 1, "the rates", "a" to { error("asked again") }) }

        assertEquals("text" to "", first.getValue("a").let { it.text to it.note })
        assertEquals("text" to "", second.getValue("a").let { it.text to it.note })
    }

    @Test
    fun `a branch that ignores cancellation - E103 after ten seconds, no join row, and the next entry returns the stored answers`() = runBlocking<Unit> {
        val store = openStore()
        val release = CompletableDeferred<Unit>()
        val stuckBegan = CompletableDeferred<Unit>()
        val stuck: Pair<String, suspend () -> String> = "stuck" to { stuckBegan.complete(Unit); withContext(NonCancellable) { release.await() }; "late" }
        val started = TimeSource.Monotonic.markNow()

        val timedOut = assertFailsWith<KaitTimeoutException> {
            withContext(Dispatchers.Default) {
                scope(store) { readChildren<String>("ask", 1, "the rates", child("a", stuckBegan), stuck, child("b", stuckBegan), keep = Keep.first(2)) }
            }
        }
        val waited = started.elapsedNow()

        assertTrue("'stuck'" in timedOut.message.orEmpty(), timedOut.message)
        assertTrue("createAgent" !in timedOut.message.orEmpty(), "the agent's timeout is not what ran out: ${timedOut.message}")
        assertTrue(waited in 10.seconds..14.seconds, "waited $waited")
        assertNull(row(store, "ask"))
        val kept = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a", never), stuck, child("b", never), keep = Keep.first(2)) }
        assertEquals(mapOf("a" to "answer of a", "b" to "answer of b"), kept)
        release.complete(Unit)
    }

    @Test
    fun `the scope is cancelled - all branches have ended, rows are kept, no join row`() = runBlocking<Unit> {
        val store = openStore()
        val entry = async(Dispatchers.Default) {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a"), child("b", never), child("c", never)) }
        }
        withTimeout(10.seconds) { while (row(store, "ask/a") == null || askedTimes().size < 3) delay(10.milliseconds) }

        entry.cancelAndJoin()

        assertTrue(entry.isCancelled)
        assertEquals(setOf("a", "b", "c"), ended.toSet(), "every branch had ended when the cancelled call returned")
        assertIs<StepRecord.Completed>(row(store, "ask/a"))
        assertNull(row(store, "ask/b"))
        assertNull(row(store, "ask"))
    }

    @Test
    fun `a branch that failed for good is stored and fails the same way on the next entry without being asked`() = runBlocking<Unit> {
        val store = openStore()
        assertFailsWith<ToolException> {
            scope(store) { readChildren<String>("ask", 1, "the rates", child("a"), child("b", fails = ToolException("rates", "no such market"))) }
        }

        val again = assertFailsWith<ReadStepFailedException> {
            scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a"), child("b")) }
        }
        val passedOver = scope(openStore()) { readChildren<String>("ask", 2, "the rates", child("a"), child("b", fails = ToolException("rates", "no such market")), keep = Keep.first(1)) }

        assertEquals("KAIT-E148", again.code)
        assertIs<StepRecord.Failed>(row(store, "ask/b"))
        assertEquals(mapOf("a" to 2, "b" to 2), askedTimes(), "version 1 asked each once, and so did version 2")
        assertEquals(mapOf("a" to "answer of a"), passedOver)
    }

    @Test
    fun `two workers without a lease - one returns its keys, the other returns the same keys or reports, and later entries return those keys`() = runBlocking<Unit> {
        val bothAsked = CompletableDeferred<Unit>()
        val waiting = AtomicInteger()
        fun racing(key: String): Pair<String, suspend () -> String> = key to {
            if (waiting.incrementAndGet() == 4) bothAsked.complete(Unit)
            withTimeoutOrNull(500.milliseconds) { bothAsked.await() }
            "answer of $key"
        }
        suspend fun worker(fast: List<String>): Result<Map<String, String>> = runCatching {
            scope(openStore()) {
                readChildren<String>("ask", 1, "the rates", *listOf("a", "b", "c").map { if (it in fast) racing(it) else child(it, never) }.toTypedArray(), keep = Keep.first(2))
            }
        }

        val results = withContext(Dispatchers.Default) {
            supervisorScope { listOf(async { worker(listOf("a", "b")) }, async { worker(listOf("b", "c")) }).awaitAll() }
        }

        val returned = results.mapNotNull { it.getOrNull() }
        assertTrue(returned.isNotEmpty(), "one worker returns: $results")
        assertEquals(1, returned.map { it.keys }.toSet().size, "the workers that return agree: $results")
        for (failure in results.mapNotNull { it.exceptionOrNull() }) {
            if (failure is CancellationException) throw failure
            val reported = failure is ReadStepNotStoredException ||
                (failure as? ExecutionConflictException)?.reason in setOf(ExecutionConflictReason.StaleVersion, ExecutionConflictReason.StepRunning)
            assertTrue(reported, "the other worker reports that it stored nothing: $failure")
        }
        val later = scope(openStore()) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b", never), child("c", never), keep = Keep.first(2)) }
        assertEquals(returned.first(), later)
        assertNotNull(row(openStore(), "ask"))
    }

    @Test
    fun `a worker that finds the run moved on by another does not wait for a branch that never answers`() = runTest {
        val clock = ownClock()
        val letB = CompletableDeferred<Unit>()
        val letC = CompletableDeferred<Unit>()
        val second = async {
            runCatching {
                scope(openStore(clock)) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b", letB), child("c", letC), keep = Keep.first(2)) }
            }
        }
        testScheduler.runCurrent()
        assertEquals(mapOf("a" to 1, "b" to 1, "c" to 1), askedTimes(), "the second worker is in its three branches")

        val first = runCatching {
            scope(openStore(clock)) { readChildren<String>("ask", 1, "the rates", "a" to { "answer of a" }, "b" to { "answer of b" }, child("c", never), keep = Keep.first(2)) }
        }
        letC.complete(Unit)
        testScheduler.runCurrent()
        letB.complete(Unit)
        val results = listOf(first, second.await())

        val returned = results.mapNotNull { it.getOrNull() }
        assertTrue(returned.isNotEmpty(), "one worker returns: $results")
        assertEquals(1, returned.map { it.keys }.toSet().size, "the workers that return agree: $results")
        for (failure in results.mapNotNull { it.exceptionOrNull() }) {
            val reported = failure is ReadStepNotStoredException ||
                (failure as? ExecutionConflictException)?.reason in setOf(ExecutionConflictReason.StaleVersion, ExecutionConflictReason.StepRunning)
            assertTrue(reported, "the other worker reports that it stored nothing: $failure")
        }
        val later = scope(openStore(clock)) { readChildren<String>("ask", 1, "the rates", child("a", never), child("b", never), child("c", never), keep = Keep.first(2)) }
        assertEquals(returned.first(), later)
    }
}
