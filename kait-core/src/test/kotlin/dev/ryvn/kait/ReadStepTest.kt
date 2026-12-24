@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.StorePoint
import dev.ryvn.kait.testlogging.CapturedLogs
import java.io.IOException
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.event.Level

@Serializable
private data class Outline(val title: String, val parts: Int)

/** A read step: what it records of each way its block can end, when it runs again, and what a later call gets. */
class ReadStepTest {
    private val store = InMemoryExecutionStore()
    private val step = StepKey("outline", 1)
    private val transient = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds)
    private var runs = 0

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        maxRetries = 0
    }

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private suspend fun outline(
        runId: String = "r1",
        on: ExecutionStore = store,
        boundTo: String = "topic",
        retry: ToolRetryPolicy = ToolRetryPolicy.Never,
        block: suspend KaitRunScope<Unit>.() -> String = { "outline" },
    ): String = agent.runScope(on, runId) {
        readStep<String>("outline", 1, boundTo = boundTo, retry = retry) {
            runs++
            block()
        }
    }

    private suspend fun recorded(runId: String = "r1"): StepRecord? = store.loadRun(runId)?.stepRecord(step)

    private fun StepRecord?.end(): JsonObject = when (this) {
        is StepRecord.Completed -> result
        is StepRecord.Failed -> error
        else -> error("no end: $this")
    }.jsonObject

    /** A failure no coroutine copies, for its constructor is its own; a copy would not have what was suppressed into it. */
    private class Reset(attempt: Int) : IOException("secret $attempt")

    /** The exception as it was thrown: a coroutine may hand on a copy of it that has it as its cause. */
    private fun Throwable.thrown(): Throwable = generateSequence(this) { e -> e.cause?.takeIf { it::class == e::class } }.last()

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    @Test
    fun `a read step records only its end, and a later call returns it without running the block`() = runTest {
        assertEquals("outline", outline())
        assertEquals("outline", outline { error("must not run") })

        assertEquals(1, runs)
        val record = assertIs<StepRecord.Completed>(recorded())
        assertNull(record.intent)
        val end = record.end()
        assertEquals(setOf("v", "kind", "version", "boundTo", "result"), end.keys)
        assertEquals("read", end.text("kind"))
        assertEquals("1", end.text("version"))
        assertTrue(end.text("boundTo")!!.startsWith("sha256:"), end.toString())
        assertEquals("outline", end.text("result"))
        assertTrue(store.loadRun("r1")!!.outcomeUnknown.isEmpty())
        val kinds = store.runRecord("r1")["events"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }
        assertFalse("step.started" in kinds, kinds.toString())
        assertEquals(1, kinds.count { it == "step.completed" }, kinds.toString())
    }

    @Test
    fun `a typed result and a null one come back as they were`() = runTest {
        suspend fun both(): Pair<Outline, String?> = agent.runScope(store, "typed") {
            readStep<Outline>("typed", 1, boundTo = JsonPrimitive(7)) { runs++; Outline("Trains", 3) } to
                readStep<String?>("none", 1, boundTo = "x") { runs++; null }
        }

        assertEquals(both(), both())
        assertEquals(2, runs)
    }

    @Test
    fun `the result stays readable after the run finished, and a step without a record runs nothing then`() = runTest {
        outline()
        store.saveRun("r1", RunStatus.Finished, JsonObject(emptyMap()), store.loadRun("r1")!!.run.version)

        assertEquals("outline", outline { error("must not run") })
        val finished = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "r1") { readStep<String>("another", 1, boundTo = "topic") { runs++; "late" } }
        }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertEquals(1, runs)
    }

    @Test
    fun `a run another process moved on refuses the step before its block`() = runTest {
        val stale = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "r1") {
                readStep<String>("first", 1, boundTo = "topic") { "first" }
                agent.runScope(store, "r1") { durableStep<String>("elsewhere", 1, boundTo = "x") { "moved on" } }
                readStep<String>("second", 1, boundTo = "topic") { runs++; "second" }
            }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals(0, runs)
    }

    @Test
    fun `a run moved on between two attempts stops the step before the next one`() = runTest {
        val stale = assertFailsWith<ExecutionConflictException> {
            outline(retry = transient) {
                agent.runScope(store, "r1") { readStep<String>("elsewhere", 1, boundTo = "x") { "moved on" } }
                throw IOException("reset")
            }
        }

        assertEquals(ExecutionConflictReason.StaleVersion, stale.reason)
        assertEquals("reset", stale.suppressed.single().message)
        assertEquals(1, runs)
        assertNull(recorded())
    }

    @Test
    fun `a record of other input is refused and neither returned nor run`() = runTest {
        outline()

        val other = assertFailsWith<KaitConfigurationException> { outline(boundTo = "another topic") }

        assertEquals("KAIT-E133", other.code)
        assertEquals(1, runs)
    }

    @Test
    fun `a failure that is not final is thrown as it is, recorded nowhere, and the next call runs the block again`() = runTest {
        val failures = listOf(
            IOException("reset"), IllegalStateException("bug"), ProviderException(400, "bad"), KaitConfigurationException("KAIT-E299", "setup"),
        )
        for (failure in failures) {
            assertSame(failure, assertFailsWith<Exception> { outline { throw failure } }.thrown())
            assertNull(recorded(), failure.toString())
        }

        assertEquals("outline", outline())
        assertEquals(5, runs)
    }

    @Test
    fun `a permanent failure is recorded with its message and never run again`() = runTest {
        assertFailsWith<ToolException> { outline(retry = transient) { throw ToolException("search", "no such page") } }
        val again = assertFailsWith<ReadStepFailedException> { outline() }

        assertEquals(1, runs)
        assertEquals("KAIT-E148", again.code)
        assertEquals(ReadStepFailure.Permanent, again.failure)
        assertTrue("no such page" in again.recordedMessage, again.recordedMessage)
        assertEquals(step, again.step)
        val end = recorded().end()
        assertEquals("Permanent", end.text("end"))
        assertEquals("KAIT-E104", end.text("code"))
        assertEquals("1", end.text("attempts"))
        assertEquals("KAIT-E133", assertFailsWith<KaitConfigurationException> { outline(boundTo = "another topic") }.code)
    }

    @Test
    fun `retries run the block again up to the policy's bound, and one that returns is recorded`() = runTest {
        assertEquals("on attempt 3", outline(retry = transient) { if (runs < 3) throw IOException("reset") else "on attempt $runs" })

        assertEquals(3, runs)
        assertIs<StepRecord.Completed>(recorded())
        assertEquals(
            listOf("Running the block of a read step again", "Running the block of a read step again"),
            CapturedLogs.from("dev.ryvn.kait.core.DurableSteps").map { it.message },
        )
    }

    @Test
    fun `retries used up are recorded without the failure's text and never run again`() = runTest {
        val last = assertFailsWith<Reset> { outline(retry = transient) { throw Reset(runs) } }
        val again = assertFailsWith<ReadStepFailedException> { outline(retry = transient) }

        assertEquals(3, runs)
        assertEquals("secret 3", last.message)
        assertEquals(listOf("secret 1", "secret 2"), last.suppressed.map { it.message })
        assertEquals(ReadStepFailure.RetriesUsedUp, again.failure)
        assertFalse("secret" in "${recorded().end()} ${again.message}")
        assertTrue("ReadStepTest.Reset" in again.recordedMessage, again.recordedMessage)
        assertEquals("3", recorded().end().text("attempts"))
        val warning = CapturedLogs.from("dev.ryvn.kait.core.DurableSteps").single { it.level == Level.WARN }
        assertEquals("The block of a read step failed on every attempt; the step is recorded as failed", warning.message)
    }

    @Test
    fun `a failure no retry can change ends the call at once and is not recorded`() = runTest {
        val failures = listOf(
            ProviderException(401, "key"), KaitConfigurationException("KAIT-E299", "setup"), UnknownToolOutcomeException("charge", "k"),
        )
        for (failure in failures) {
            runs = 0
            assertSame(failure, assertFailsWith<Exception> { outline(retry = transient) { throw failure } }.thrown())
            assertEquals(1, runs, failure.toString())
            assertNull(recorded())
        }
    }

    @Test
    fun `a result that cannot be encoded is a final failure of its own`() = runTest {
        suspend fun score(): Double = agent.runScope(store, "r1") {
            readStep<Double>("outline", 1, boundTo = "topic", retry = transient) { runs++; Double.NaN }
        }

        val first = assertFailsWith<KaitConfigurationException> { score() }
        val again = assertFailsWith<ReadStepFailedException> { score() }

        assertEquals("KAIT-E132", first.code)
        assertEquals(ReadStepFailure.ResultNotEncodable, again.failure)
        assertEquals(1, runs)
        assertEquals("ResultNotEncodable", recorded().end().text("end"))
    }

    @Test
    fun `a recorded result that does not decode is refused and not run again`() = runTest {
        outline { "words" }

        val unread = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "r1") { readStep<Outline>("outline", 1, boundTo = "topic") { runs++; Outline("", 0) } }
        }

        assertEquals("KAIT-E132", unread.code)
        assertEquals(1, runs)
    }

    @Test
    fun `a cancellation is recorded nowhere and the next call runs the block again`() = runTest {
        val inside = CompletableDeferred<Unit>()
        val call = launch { outline { inside.complete(Unit); awaitCancellation() } }
        inside.await()
        call.cancelAndJoin()

        assertNull(recorded())
        assertEquals("outline", outline())
        assertEquals(2, runs)
    }

    @Test
    fun `a time limit of the block's own is one failed attempt, and a cancelled job of its own is no final failure`() = runTest {
        assertEquals("outline", outline(retry = transient) { if (runs == 1) withTimeout(5) { awaitCancellation() } else "outline" })
        assertEquals(2, runs)

        val own = assertFailsWith<IllegalStateException> {
            outline("own-job", retry = transient) { throw CancellationException("a job of the block") }
        }
        assertIs<CancellationException>(own.cause)
        assertEquals(3, runs)
        assertNull(recorded("own-job"))
    }

    @Test
    fun `a save the store refuses is its own ending, and the next call runs the block again`() = runTest {
        val faulty = FaultyStore(store).apply { refuse(StorePoint.StepEnd) }

        val notStored = assertFailsWith<ReadStepNotStoredException> { outline(on = faulty) }

        faulty.assertEveryFaultFired()
        assertEquals("KAIT-E147", notStored.code)
        assertEquals(RunOutcome.CheckpointFailure, notStored.outcome)
        assertIs<ExecutionConflictException>(notStored.cause)
        assertEquals("r1" to step, notStored.runId to notStored.step)
        assertNull(recorded())
        assertEquals("outline", outline())
        assertEquals(2, runs)
    }

    @Test
    fun `a save the store fails is tried again without the block, and gives up as not stored`() = runTest {
        val once = FaultyStore(store).apply { fail(StorePoint.StepEnd) }
        assertEquals("outline", outline(on = once))
        assertEquals(1, runs)

        val down = FaultyStore(store).apply { failEvery(StorePoint.StepEnd) }
        val notStored = assertFailsWith<ReadStepNotStoredException> { outline("down", on = down) }
        assertEquals(RunOutcome.CheckpointFailure, assertIs<StoreConnectionException>(notStored.cause).outcome)
        assertEquals(2, runs)
        assertNull(recorded("down"))
    }

    @Test
    fun `a save whose answer was lost is read back before anything is repeated`() = runTest {
        val once = FaultyStore(store).apply { loseAnswer(StorePoint.StepEnd) }
        assertEquals("outline", outline(on = once))

        // Every answer is lost, so the call learns only from the run itself that its first try was taken.
        val lossy = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
                store.completeStep(runId, step, result, expectedVersion)
                throw StoreConnectionException(runId, step, "The answer was lost.", IOException("reset"))
            }
        }
        val both = agent.runScope(lossy, "lossy") {
            readStep<String>("outline", 1, boundTo = "topic") { runs++; "outline" } to
                readStep<String>("next", 1, boundTo = "topic") { runs++; "next" }
        }
        assertEquals("outline" to "next", both)
        assertEquals(3, runs)
        assertIs<StepRecord.Completed>(recorded("lossy"))
    }

    @Test
    fun `a failure the store does not take is thrown with why, and the next call runs the block again`() = runTest {
        val faulty = FaultyStore(store).apply { refuse(StorePoint.StepEnd) }

        val failure = assertFailsWith<ToolException> { outline(on = faulty) { throw ToolException("search", "no such page") } }

        assertIs<ReadStepNotStoredException>(failure.suppressed.single())
        assertNull(recorded())
        assertEquals("outline", outline())
        assertEquals(2, runs)
    }

    @Test
    fun `parallel branches each under an id of their own are all recorded`() = runTest {
        suspend fun branches(): List<String> = agent.runScope(store, "r1") {
            coroutineScope {
                List(8) { n -> async { readStep<String>("branch:$n", 1, boundTo = "topic $n") { runs++; "part $n" } } }.awaitAll()
            }
        }

        assertEquals(List(8) { "part $it" }, branches())
        assertEquals(List(8) { "part $it" }, branches())
        assertEquals(8, runs)
    }

    @Test
    fun `two scopes that begin one read step at once - one runs its block and the other is told that it is running`() = runBlocking<Unit> {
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
        val inBlock = AtomicInteger()
        val together = AtomicInteger()
        suspend fun worker(): Result<String> = runCatching {
            agent.runScope(slow, "r1") {
                readStep<String>("outline", 1, boundTo = "topic") {
                    runs++
                    together.accumulateAndGet(inBlock.incrementAndGet(), ::maxOf)
                    delay(50)
                    inBlock.decrementAndGet()
                    "outline"
                }
            }
        }

        val results = coroutineScope {
            val first = async(Dispatchers.Default) { worker() }
            firstNamesItsConfiguration.await()
            val second = async(Dispatchers.Default) { worker() }
            second.join()
            goOn.complete(Unit)
            listOf(first.await(), second.await())
        }

        assertEquals(1, together.get(), "blocks of one read step running at the same time: $results")
        assertEquals(1, runs)
        assertEquals("outline", results.first().getOrThrow())
        val told = assertIs<ExecutionConflictException>(results.last().exceptionOrNull(), "the second scope: $results")
        assertEquals(ExecutionConflictReason.StepRunning, told.reason)
    }

    @Test
    fun `a durable step whose start is on its way and a read step under its id - the store takes one of them`() = runBlocking<Unit> {
        val startOnItsWay = CompletableDeferred<Unit>()
        val readInBlock = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val slow = object : RunRecords by store, RunLeases {
            override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = store.withRunLease(runId, block)

            override suspend fun checkRunLease(runId: String) = store.checkRunLease(runId)

            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                startOnItsWay.complete(Unit)
                readInBlock.await()
                return store.startStep(runId, step, intent, expectedVersion).also { started.complete(Unit) }
            }
        }
        var durableRuns = 0

        val (durable, read) = coroutineScope {
            val durable = async(Dispatchers.Default) {
                runCatching { agent.runScope(slow, "r1") { durableStep<String>("outline", 1, boundTo = "topic") { durableRuns++; "durable" } } }
            }
            startOnItsWay.await()
            val read = async(Dispatchers.Default) {
                runCatching {
                    agent.runScope(slow, "r1") {
                        readStep<String>("outline", 1, boundTo = "topic") { runs++; readInBlock.complete(Unit); started.await(); "read" }
                    }
                }
            }
            durable.await() to read.await()
        }

        assertEquals("durable", durable.getOrThrow())
        assertEquals(1, durableRuns)
        assertEquals(1, runs, "the read's block has no effect outside and may run")
        val notStored = assertIs<ReadStepNotStoredException>(read.exceptionOrNull(), "the read step: $read")
        assertEquals(ExecutionConflictReason.StaleVersion, assertIs<ExecutionConflictException>(notStored.cause).reason)
        val record = assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(StepKey("outline", 1)))
        assertEquals(JsonPrimitive("durable"), record.result.jsonObject["result"])
        val later = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "r1") { readStep<String>("outline", 1, boundTo = "topic") { runs++; "again" } }
        }
        assertEquals("KAIT-E133", later.code)
        assertEquals(1, runs)
    }

    @Test
    fun `nothing else starts under the id of a read step whose block is running`() = runTest {
        val inside = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        agent.runScope(store, "r1") {
            coroutineScope {
                val first = async { readStep<String>("outline", 1, boundTo = "topic") { inside.complete(Unit); finish.await(); "outline" } }
                inside.await()
                val second = assertFailsWith<ExecutionConflictException> {
                    readStep<String>("outline", 1, boundTo = "topic") { runs++; "twice" }
                }
                val durable = assertFailsWith<ExecutionConflictException> {
                    durableStep<String>("outline", 1, boundTo = "topic") { runs++; "write" }
                }
                assertEquals(listOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepRunning), listOf(second.reason, durable.reason))
                finish.complete(Unit)
                assertEquals("outline", first.await())
            }
        }
        assertEquals(0, runs)
        assertNull(recorded()!!.intent)
        assertEquals("outline", outline { error("must not run") })
    }

    @Test
    fun `a read step inside a durable step is kept when the durable step is not`() = runTest {
        assertFailsWith<ToolException> {
            agent.runScope(store, "r1") {
                durableStep<String>("report", 1, boundTo = "topic") {
                    readStep<String>("outline", 1, boundTo = "topic") { runs++; "outline" }
                    throw ToolException("report", "nothing was written")
                }
            }
        }

        val report = agent.runScope(store, "r1") {
            durableStep<String>("report", 2, boundTo = "topic") {
                "report on " + readStep<String>("outline", 1, boundTo = "topic") { runs++; "outline" }
            }
        }
        assertEquals("report on outline", report)
        assertEquals(1, runs)
    }

    @Test
    fun `a read step that fails inside a durable step leaves the durable step started`() = runTest {
        assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "r1") {
                durableStep<String>("report", 1, boundTo = "topic") {
                    readStep<String>("outline", 1, boundTo = "topic") { throw IOException("reset") }
                }
            }
        }

        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(StepKey("report", 1)))
        assertNull(recorded())
    }

    @Test
    fun `a read step holds other read steps, and what they returned is kept when it runs again`() = runTest {
        suspend fun summary(fail: Boolean): String = outline {
            val part = readStep<String>("part", 1, boundTo = "part") { runs += 10; "part" }
            if (fail) throw IOException("reset") else "summary of $part"
        }

        assertFailsWith<IOException> { summary(fail = true) }
        assertEquals("summary of part", summary(fail = false))
        assertEquals(12, runs)
    }

    @Test
    fun `the run's record shows a read step's end as no write, and says what a run it failed can do`() = runTest {
        outline("returned")
        assertFailsWith<ToolException> { outline("failed") { throw ToolException("outline", "no topic") } }
        val faults = FaultyStore(store).apply { failEvery(StorePoint.StepEnd) }
        assertFailsWith<ReadStepNotStoredException> { outline("not-stored", on = faults) }

        suspend fun steps(runId: String) = store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }
            .filter { it.text("kind")!!.startsWith("step.") }.map { it.text("kind") to it.text("write") }
        suspend fun next(runId: String) = store.runRecord(runId)["summary"]!!.jsonObject.let { it.text("next") to it["uncertain"]!!.jsonArray.size }
        assertEquals(listOf<Pair<String?, String?>>("step.completed" to "false"), steps("returned"))
        assertEquals("done" to 0, next("returned"))
        assertEquals(listOf<Pair<String?, String?>>("step.failed" to "false"), steps("failed"))
        assertEquals("inspect" to 0, next("failed"))
        assertEquals(emptyList(), steps("not-stored"))
        assertEquals("resume" to 0, next("not-stored"))
    }

    @Test
    fun `a scope without a store and one from before read steps run nothing`() = runTest {
        val noStore = assertFailsWith<KaitConfigurationException> {
            agent.runScope { readStep<String>("outline", 1, boundTo = "topic") { runs++; "outline" } }
        }
        assertEquals("KAIT-E210", noStore.code)

        assertFailsWith<UnsupportedOperationException> {
            EarlierScope().readStep("outline", 1, JsonPrimitive("topic"), String.serializer()) { runs++; "outline" }
        }
        assertEquals(0, runs)
    }

    /** A run scope written before read steps, which does not override them. */
    private class EarlierScope : KaitRunScope<Unit>() {
        override val runId: String = "earlier"
        override val model: ModelPort get() = error("no model")
        override val tools: ToolPort get() = error("no tools")
        override val usage: Usage = Usage()

        override suspend fun <T> childScope(block: suspend KaitRunScope<Unit>.() -> T): T = block()

        override suspend fun <T> durableStep(
            id: String,
            version: Int,
            boundTo: JsonElement,
            serializer: KSerializer<T>,
            block: suspend KaitRunScope<Unit>.() -> T,
        ): T = block()

        override suspend fun callAfterApproval(
            id: String,
            version: Int,
            toolName: String,
            arguments: JsonObject,
            principal: String,
            tenant: String,
            domainVersion: String,
            expiresAt: Instant,
        ): ApprovalCall = error("no approvals")
    }
}
