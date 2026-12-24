package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ApprovalRecord
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.LimitTotal
import dev.ryvn.kait.RunOutcome
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.StoredRun
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64


/**
 * Who asks a run to stop in the contract's cases. A case looks for these names in the whole text of a run record, which
 * holds random ids: UUIDs, of the letters a to f, digits and `-`, and references in base64url, of letters, digits, `-`
 * and `_`. The `@` is in neither alphabet, nor in a time or a number, so a name is found only where a store wrote it.
 */
internal const val STOP_ASKER: String = "ada@desk"

/** A second person who asks; see [STOP_ASKER]. */
internal const val STOP_OTHER: String = "grace@desk"

/**
 * JUnit 5 contract every [ExecutionStore] must pass; extend it, implement [createStore], and declare JUnit Jupiter
 * (API and engine) for your tests: kait-test is compiled against JUnit Jupiter API 5.10 but does not bring it, so
 * `FakeModel` users get no JUnit. Override [openSameStorage] to return a store on a new connection or data source over the same storage, so
 * the concurrency and restart cases cross instances. Hooks run on the test thread; [disposeStore] runs after every
 * case, including failures, and a hook exception fails the case. A store that does not implement `listRuns` passes the case
 * about it when every such call throws KAIT-E245, as the default does. One that wraps another store and does not forward
 * `stepOutput` passes when reading a kept output throws KAIT-E251, as the default does. The cases about the limits of a tool
 * pass for a store whose `limitTotal` or `addToLimitTotal` throws KAIT-E249, as the default does: the runtime then runs
 * nothing that counts. Those about a note pass for a store that decides nothing and throws KAIT-E253, as the default does, and
 * those about a request to stop a run check a store that implements [RunStops].
 */
@ExperimentalKaitApi
public abstract class ExecutionStoreContract {

    /** Creates a store over new, empty storage that reads time from [clock]; called before each test. */
    protected abstract fun createStore(clock: Clock): ExecutionStore

    /** Opens another store over the storage of the last [createStore], as a second process would; the default reuses it. */
    protected open fun openSameStorage(clock: Clock): ExecutionStore = store

    /** Releases the storage after each test. */
    protected open fun disposeStore() {}

    /**
     * Removes finished run [runId] from [store] as the store's own retention would, such as an in-memory store evicting
     * it, and returns true. The default returns false, for a store that never removes a run on its own; the case that
     * needs a removed run then checks nothing.
     */
    protected open fun removeFinishedRun(store: ExecutionStore, runId: String): Boolean = false

    private val clock = SettableClock(Instant.parse("2026-01-05T09:00:00Z"))
    private lateinit var store: ExecutionStore
    private val second: ExecutionStore by lazy { openSameStorage(clock) }

    /**
     * Creates the store under test before each contract case. Public only because JUnit runs it, like the test cases;
     * do not call it, and customise setup through [createStore] instead.
     */
    @BeforeEach
    public fun openStore() {
        store = createStore(clock)
    }

    /**
     * Releases the store after each contract case via [disposeStore]. Public only because JUnit runs it; do not call
     * it, and customise cleanup through [disposeStore] instead.
     */
    @AfterEach
    public fun closeStore() {
        disposeStore()
    }

    @Test
    public fun `load of an unknown run returns null`(): Unit = runBlocking {
        assertNull(store.loadRun("unknown"))
        assertNull(store.loadApproval("unknown", "approval"))
    }

    @Test
    public fun `a new run is created at no version and round-trips its status and state`(): Unit = runBlocking {
        val state = buildJsonObject {
            put("input", "Book a room for 2, 今晚七點, \"quoted\" \\ backslash\nnew line")
            put("party", 2)
            put("budget", 240.5)
            putJsonArray("areas") {
                add("garden")
                add(JsonNull)
            }
            putJsonObject("nested") { put("deep", true) }
        }

        val version = store.saveRun(RUN, RunStatus.Running, state, RunSnapshot.NO_VERSION)

        assertTrue(version > RunSnapshot.NO_VERSION)
        assertEquals(StoredRun(RunSnapshot(RUN, RunStatus.Running, state, version), emptyList(), emptyList()), store.loadRun(RUN))
    }

    @Test
    public fun `each change returns a greater version that load reports`(): Unit = runBlocking {
        val created = newRun()
        val waiting = store.saveRun(RUN, RunStatus.Waiting, state("waiting"), created)
        val started = store.startStep(RUN, book, intent, waiting)
        val completed = store.completeStep(RUN, book, result, started)
        val requested = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), completed)

        assertEquals(listOf(created, waiting, started, completed, requested), listOf(created, waiting, started, completed, requested).sorted().distinct())
        assertEquals(RunSnapshot(RUN, RunStatus.Waiting, state("waiting"), requested), store.loadRun(RUN)!!.run)
    }

    @Test
    public fun `stale run version conflicts and leaves the run unchanged`(): Unit = runBlocking {
        val first = newRun()
        val saved = store.saveRun(RUN, RunStatus.Running, state("second"), first)

        val conflict = conflictOf { store.saveRun(RUN, RunStatus.Running, state("stale write"), first) }

        assertEquals(ExecutionConflictReason.StaleVersion, conflict.reason)
        assertEquals(RUN, conflict.runId)
        assertEquals(first, conflict.expectedVersion)
        assertEquals(saved, conflict.actualVersion)
        assertEquals(RunSnapshot(RUN, RunStatus.Running, state("second"), saved), store.loadRun(RUN)!!.run)
    }

    @Test
    public fun `creating a run that already exists conflicts`(): Unit = runBlocking {
        val version = newRun()

        val conflict = conflictOf { store.saveRun(RUN, RunStatus.Running, state("second creator"), RunSnapshot.NO_VERSION) }

        assertEquals(ExecutionConflictReason.StaleVersion, conflict.reason)
        assertEquals(version, conflict.actualVersion)
        assertEquals(state("created"), store.loadRun(RUN)!!.run.state)
    }

    @Test
    public fun `expected version that the run never reached conflicts and creates nothing`(): Unit = runBlocking {
        val absent = conflictOf { store.saveRun("never-saved", RunStatus.Running, state("x"), 3) }
        val absentStep = conflictOf { store.startStep("never-saved", book, intent, 1) }
        val version = newRun()
        val ahead = conflictOf { store.saveRun(RUN, RunStatus.Running, state("x"), version + 5) }

        assertEquals(RunSnapshot.NO_VERSION, absent.actualVersion)
        assertEquals(RunSnapshot.NO_VERSION, absentStep.actualVersion)
        assertNull(store.loadRun("never-saved"))
        assertEquals(ExecutionConflictReason.StaleVersion, ahead.reason)
        assertEquals(version, ahead.actualVersion)
    }

    @Test
    public fun `a finished run is never changed again`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())
        val finished = store.saveRun(RUN, RunStatus.Finished, state("done"), started)

        val refusals = listOf(
            conflictOf { store.saveRun(RUN, RunStatus.Running, state("again"), finished) },
            conflictOf { store.saveRun(RUN, RunStatus.Running, state("recreate"), RunSnapshot.NO_VERSION) },
            conflictOf { store.startStep(RUN, search, intent, finished) },
            conflictOf { store.failStep(RUN, book, error, finished) },
            conflictOf { store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), finished) },
        )

        refusals.forEach { assertEquals(ExecutionConflictReason.RunFinished, it.reason, it.message) }
        val loaded = store.loadRun(RUN)!!
        assertEquals(RunSnapshot(RUN, RunStatus.Finished, state("done"), finished), loaded.run)
        assertEquals(listOf(StepRecord.Started(book, intent, started)), loaded.steps.map { it.startTimeChecked() })
    }

    @Test
    public fun `a run created again after the store removed it never gets a version the removed run had`(): Unit = runBlocking {
        var version = newRun()
        val removed = mutableListOf(version)
        repeat(3) { version = store.saveRun(RUN, RunStatus.Running, state("moved $it"), version).also(removed::add) }
        removed += store.saveRun(RUN, RunStatus.Finished, state("done"), version)
        if (!removeFinishedRun(store, RUN)) return@runBlocking
        assertNull(store.loadRun(RUN))

        var again = store.saveRun(RUN, RunStatus.Running, state("again"), RunSnapshot.NO_VERSION)
        val recreated = mutableListOf(again)
        repeat(removed.size) { again = store.saveRun(RUN, RunStatus.Running, state("again $it"), again).also(recreated::add) }

        assertEquals(emptySet<Long>(), removed.toSet() intersect recreated.toSet())
        removed.forEach { stale -> assertEquals(ExecutionConflictReason.StaleVersion, conflictOf { store.startStep(RUN, book, intent, stale) }.reason) }
        assertEquals(emptyList<StepRecord>(), store.loadRun(RUN)!!.steps)
    }

    @Test
    public fun `invalid versions limits and ids are rejected without touching the store`(): Unit = runBlocking {
        val version = newRun()

        rejects { store.saveRun(RUN, RunStatus.Running, state("x"), -1) }
        rejects { store.startStep(RUN, book, intent, RunSnapshot.NO_VERSION) }
        rejects { store.completeStep(RUN, book, result, -1) }
        rejects { store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), RunSnapshot.NO_VERSION) }
        rejects { store.requestApproval(RUN, "ap-1", binding, clock.instant(), version) }
        rejects { store.listResumableRuns(0) }

        assertEquals(StoredRun(RunSnapshot(RUN, RunStatus.Running, state("created"), version), emptyList(), emptyList()), store.loadRun(RUN))
    }

    @Test
    public fun `a started step keeps its intent and is reported as outcome unknown`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())

        val loaded = store.loadRun(RUN)!!

        assertEquals(StepRecord.Started(book, intent, started), loaded.stepRecord(book).startTimeChecked())
        assertEquals(listOf(StepRecord.Started(book, intent, started)), loaded.outcomeUnknown.map { it.startTimeChecked() })
        assertEquals(started, loaded.run.version)
    }

    @Test
    public fun `a step whose outcome is unknown is never started again, not even at the current version with the same intent`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())

        val same = conflictOf { store.startStep(RUN, book, intent, started) }
        val other = conflictOf { store.startStep(RUN, book, json("attempt" to "second"), started) }

        listOf(same, other).forEach { conflict ->
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict.reason)
            assertEquals(book, conflict.step)
            assertEquals(RunOutcome.UnknownOutcome, conflict.outcome)
            assertTrue(conflict.message!!.contains("completeStep or failStep"), conflict.message)
        }
        val loaded = store.loadRun(RUN)!!
        assertEquals(listOf(StepRecord.Started(book, intent, started)), loaded.steps.map { it.startTimeChecked() })
        assertEquals(started, loaded.run.version)
    }

    @Test
    public fun `the store's time is its clock's instant on every instance over the storage`(): Unit = runBlocking {
        assertEquals(clock.instant(), store.now())
        clock.advance(Duration.ofMinutes(7))
        assertEquals(clock.instant(), store.now())
        assertEquals(clock.instant(), second.now())
    }

    @Test
    public fun `a lease in a started step's intent reads back on another instance and is timed by the store's time`(): Unit = runBlocking {
        val created = newRun()
        val leaseUntil = store.now().plus(Duration.ofMinutes(2))
        val leased = buildJsonObject {
            put("v", 1)
            put("owner", "process-a")
            put("leaseUntil", leaseUntil.toString())
        }
        val started = store.startStep(RUN, book, leased, created)

        val seen = second.loadRun(RUN)!!.steps.single { it.step == book }
        assertTrue(seen is StepRecord.Started, "the leased step reads back as $seen")
        assertEquals(leased, seen.intent)
        assertTrue(second.now().isBefore(leaseUntil))
        conflictOf { second.startStep(RUN, book, leased, created) }
        conflictOf { second.startStep(RUN, book, leased, started) }
        clock.advance(Duration.ofMinutes(2))
        assertTrue(!second.now().isBefore(leaseUntil))
        assertTrue(!store.now().isBefore(leaseUntil))
        assertEquals(StoredRun(RunSnapshot(RUN, RunStatus.Running, state("created"), started), listOf(seen), emptyList()), second.loadRun(RUN))
    }

    @Test
    public fun `a started step's start time is the store clock's instant at the start, or is not recorded`(): Unit = runBlocking {
        val firstAt = clock.instant()
        val first = store.startStep(RUN, book, intent, newRun())
        clock.advance(Duration.ofSeconds(90))
        val secondAt = clock.instant()
        store.startStep(RUN, search, intent, first)
        clock.advance(Duration.ofMinutes(5))

        listOf(store.loadRun(RUN)!!, second.loadRun(RUN)!!).forEach { loaded ->
            val times = loaded.outcomeUnknown.associate { it.step to it.startedAt }
            assertEquals(setOf(book, search), times.keys)
            if (times.values.any { it != null }) {
                assertEquals(mapOf(book to firstAt, search to secondAt), times)
            }
        }
    }

    @Test
    public fun `completing a started step records the result and keeps the intent`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())

        val completed = store.completeStep(RUN, book, result, started)

        val loaded = store.loadRun(RUN)!!
        assertEquals(StepRecord.Completed(book, intent, result, completed), loaded.stepRecord(book))
        assertEquals(emptyList<StepRecord.Started>(), loaded.outcomeUnknown)
    }

    @Test
    public fun `tool call arguments in a run's state and in a step's intent come back with every number spelled as written`(): Unit = runBlocking {
        val state = buildJsonObject { putJsonArray("calls") { add(numbers) } }
        val created = store.saveRun(RUN, RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep(RUN, book, buildJsonObject { put("arguments", numbers) }, created)

        val loaded = second.loadRun(RUN)!!

        assertEquals("""{"calls":[$NUMBERS]}""", loaded.run.state.toString())
        assertEquals("""{"arguments":$NUMBERS}""", (loaded.stepRecord(book) as StepRecord.Started).intent.toString())
    }

    @Test
    public fun `a step's result comes back with every number spelled as written`(): Unit = runBlocking {
        store.completeStep(RUN, book, numbers, store.startStep(RUN, book, intent, newRun()))

        assertEquals(NUMBERS, (second.loadRun(RUN)!!.stepRecord(book) as StepRecord.Completed).result.toString())
    }

    @Test
    public fun `repeating an identical completion is idempotent and returns the version that recorded it`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())
        val completed = store.completeStep(RUN, book, result, started)

        val atCurrent = store.completeStep(RUN, book, result, completed)
        val atStale = store.completeStep(RUN, book, result, started)
        val later = store.saveRun(RUN, RunStatus.Running, state("later"), completed)
        val afterLaterChange = store.completeStep(RUN, book, result, started)

        assertEquals(listOf(completed, completed, completed), listOf(atCurrent, atStale, afterLaterChange))
        val loaded = store.loadRun(RUN)!!
        assertEquals(later, loaded.run.version)
        assertEquals(listOf(StepRecord.Completed(book, intent, result, completed)), loaded.steps)
    }

    @Test
    public fun `a completion with a different result conflicts and keeps the first result`(): Unit = runBlocking {
        val completed = store.completeStep(RUN, book, result, store.startStep(RUN, book, intent, newRun()))

        val conflict = conflictOf { store.completeStep(RUN, book, json("booking" to "B-2"), completed) }

        assertEquals(ExecutionConflictReason.StepCompleted, conflict.reason)
        assertEquals(book, conflict.step)
        val loaded = store.loadRun(RUN)!!
        assertEquals(StepRecord.Completed(book, intent, result, completed), loaded.stepRecord(book))
        assertEquals(completed, loaded.run.version)
    }

    @Test
    public fun `a completed step cannot be started or failed`(): Unit = runBlocking {
        val completed = store.completeStep(RUN, book, result, store.startStep(RUN, book, intent, newRun()))

        val start = conflictOf { store.startStep(RUN, book, intent, completed) }
        val fail = conflictOf { store.failStep(RUN, book, error, completed) }

        assertEquals(ExecutionConflictReason.StepCompleted, start.reason)
        assertEquals(ExecutionConflictReason.StepCompleted, fail.reason)
        assertEquals(StepRecord.Completed(book, intent, result, completed), store.loadRun(RUN)!!.stepRecord(book))
    }

    @Test
    public fun `a confirmed failure is final and repeating the identical failure is idempotent`(): Unit = runBlocking {
        val failed = store.failStep(RUN, book, error, store.startStep(RUN, book, intent, newRun()))

        val repeated = store.failStep(RUN, book, error, failed)
        val otherError = conflictOf { store.failStep(RUN, book, json("error" to "other"), failed) }
        val complete = conflictOf { store.completeStep(RUN, book, result, failed) }
        val start = conflictOf { store.startStep(RUN, book, intent, failed) }

        assertEquals(failed, repeated)
        listOf(otherError, complete, start).forEach { assertEquals(ExecutionConflictReason.StepFailed, it.reason, it.message) }
        assertEquals(StepRecord.Failed(book, intent, error, failed), store.loadRun(RUN)!!.stepRecord(book))
    }

    @Test
    public fun `a step can be completed or failed without a recorded start`(): Unit = runBlocking {
        val completed = store.completeStep(RUN, search, result, newRun())
        val failed = store.failStep(RUN, StepKey("validate", 1), error, completed)

        val loaded = store.loadRun(RUN)!!
        assertEquals(
            listOf(
                StepRecord.Completed(search, null, result, completed),
                StepRecord.Failed(StepKey("validate", 1), null, error, failed),
            ),
            loaded.steps,
        )
    }

    @Test
    public fun `an end recorded without a start is final and repeating it is idempotent`(): Unit = runBlocking {
        val validate = StepKey("validate", 1)
        val created = newRun()
        val completed = store.completeStep(RUN, search, result, created)
        val failed = store.failStep(RUN, validate, error, completed)

        assertEquals(completed, store.completeStep(RUN, search, result, created))
        assertEquals(failed, store.failStep(RUN, validate, error, completed))
        val refusals = listOf(
            conflictOf { store.completeStep(RUN, search, json("booking" to "B-2"), failed) },
            conflictOf { store.startStep(RUN, search, intent, failed) },
            conflictOf { store.completeStep(RUN, validate, result, failed) },
            conflictOf { store.startStep(RUN, validate, intent, failed) },
        )

        assertEquals(
            listOf(
                ExecutionConflictReason.StepCompleted, ExecutionConflictReason.StepCompleted,
                ExecutionConflictReason.StepFailed, ExecutionConflictReason.StepFailed,
            ),
            refusals.map { it.reason },
        )
        val loaded = store.loadRun(RUN)!!
        assertEquals(failed, loaded.run.version)
        assertEquals(listOf(StepRecord.Completed(search, null, result, completed), StepRecord.Failed(validate, null, error, failed)), loaded.steps)
    }

    @Test
    public fun `a new step version is a separate step`(): Unit = runBlocking {
        val first = store.startStep(RUN, book, intent, newRun())

        val next = store.startStep(RUN, StepKey(book.id, book.version + 1), intent, first)

        val loaded = store.loadRun(RUN)!!
        assertEquals(StepRecord.Started(book, intent, first), loaded.stepRecord(book).startTimeChecked())
        assertEquals(
            StepRecord.Started(StepKey(book.id, book.version + 1), intent, next),
            loaded.stepRecord(StepKey(book.id, book.version + 1)).startTimeChecked(),
        )
    }

    @Test
    public fun `an unknown outcome is reconciled by recording what the application confirmed`(): Unit = runBlocking {
        val bookStarted = store.startStep(RUN, book, intent, newRun())
        val searchStarted = store.startStep(RUN, search, intent, bookStarted)
        assertEquals(listOf(book, search), store.loadRun(RUN)!!.outcomeUnknown.map { it.step })

        val noEffect = store.failStep(RUN, book, error, searchStarted)
        val effect = store.completeStep(RUN, search, result, noEffect)

        val loaded = store.loadRun(RUN)!!
        assertEquals(emptyList<StepRecord.Started>(), loaded.outcomeUnknown)
        assertEquals(
            listOf(StepRecord.Failed(book, intent, error, noEffect), StepRecord.Completed(search, intent, result, effect)),
            loaded.steps,
        )
    }

    @Test
    public fun `a stale step write conflicts and records nothing`(): Unit = runBlocking {
        val created = newRun()
        val moved = store.saveRun(RUN, RunStatus.Running, state("moved on"), created)

        val start = conflictOf { store.startStep(RUN, book, intent, created) }
        val complete = conflictOf { store.completeStep(RUN, search, result, created) }

        listOf(start, complete).forEach {
            assertEquals(ExecutionConflictReason.StaleVersion, it.reason)
            assertEquals(created, it.expectedVersion)
            assertEquals(moved, it.actualVersion)
        }
        assertEquals(emptyList<StepRecord>(), store.loadRun(RUN)!!.steps)
    }

    @Test
    public fun `steps load in the order their state was recorded`(): Unit = runBlocking {
        val bookStarted = store.startStep(RUN, book, intent, newRun())
        val searchStarted = store.startStep(RUN, search, intent, bookStarted)
        store.completeStep(RUN, book, result, searchStarted)

        assertEquals(listOf(search, book), store.loadRun(RUN)!!.steps.map { it.step })
    }

    @Test
    public fun `a requested approval is pending, keeps its binding and moves the run version`(): Unit = runBlocking {
        val created = newRun()
        val expiresAt = inTenMinutes()

        val requested = store.requestApproval(RUN, "ap-1", binding, expiresAt, created)

        val expected = ApprovalRecord("ap-1", binding, expiresAt, ApprovalState.Pending, null, null)
        assertTrue(requested > created)
        assertEquals(expected, store.loadApproval(RUN, "ap-1"))
        val loaded = store.loadRun(RUN)!!
        assertEquals(listOf(expected), loaded.approvals)
        assertEquals(requested, loaded.run.version)
    }

    @Test
    public fun `approvals load in the order they were requested`(): Unit = runBlocking {
        var version = newRun()
        listOf("ap-2", "ap-10", "ap-1").forEach { approvalId ->
            version = store.requestApproval(RUN, approvalId, binding, inTenMinutes(), version)
        }

        assertEquals(listOf("ap-2", "ap-10", "ap-1"), store.loadRun(RUN)!!.approvals.map { it.approvalId })
        assertEquals(listOf("ap-2", "ap-10", "ap-1"), second.loadRun(RUN)!!.approvals.map { it.approvalId })
    }

    @Test
    public fun `saving the run state never changes its approvals`(): Unit = runBlocking {
        var version = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        version = store.requestApproval(RUN, "ap-2", binding, inTenMinutes(), version)
        store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice")
        val before = store.loadRun(RUN)!!.approvals

        version = store.saveRun(RUN, RunStatus.Waiting, JsonObject(emptyMap()), version)
        store.saveRun(RUN, RunStatus.Running, JsonNull, version)

        assertEquals(before, store.loadRun(RUN)!!.approvals)
        assertEquals(listOf(ApprovalState.Approved, ApprovalState.Pending), before.map { it.state })
    }

    @Test
    public fun `an approval id already used in the run conflicts`(): Unit = runBlocking {
        val requested = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())

        val conflict = conflictOf { store.requestApproval(RUN, "ap-1", binding.withDomainVersion("quote-7@4"), inTenMinutes(), requested) }

        assertEquals(ExecutionConflictReason.ApprovalExists, conflict.reason)
        assertEquals("ap-1", conflict.approvalId)
        assertEquals(binding, store.loadApproval(RUN, "ap-1")!!.binding)
        assertEquals(requested, store.loadRun(RUN)!!.run.version)
    }

    @Test
    public fun `an approval request at a stale version conflicts`(): Unit = runBlocking {
        val created = newRun()
        store.saveRun(RUN, RunStatus.Running, state("moved on"), created)

        val conflict = conflictOf { store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), created) }

        assertEquals(ExecutionConflictReason.StaleVersion, conflict.reason)
        assertNull(store.loadApproval(RUN, "ap-1"))
    }

    @Test
    public fun `an approval whose binding names another run is rejected without touching either run`(): Unit = runBlocking {
        val created = newRun()
        val other = store.saveRun("another-run", RunStatus.Running, state("other"), RunSnapshot.NO_VERSION)

        rejects { store.requestApproval("another-run", "ap-1", binding, inTenMinutes(), other) }
        rejects { store.requestApproval(RUN, "ap-1", binding.withRunId("another-run"), inTenMinutes(), created) }

        assertNull(store.loadApproval(RUN, "ap-1"))
        assertNull(store.loadApproval("another-run", "ap-1"))
        assertEquals(created, store.loadRun(RUN)!!.run.version)
        assertEquals(other, store.loadRun("another-run")!!.run.version)
    }

    @Test
    public fun `approving records who decided and permits exactly the bound call until expiry`(): Unit = runBlocking {
        val expiresAt = inTenMinutes()
        val requested = store.requestApproval(RUN, "ap-1", binding, expiresAt, newRun())
        clock.advance(Duration.ofMinutes(2))
        val decidedAt = clock.instant()

        val approved = store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice")

        val expected = ApprovalRecord("ap-1", binding, expiresAt, ApprovalState.Approved, "alice", decidedAt)
        assertEquals(expected, approved)
        assertEquals(expected, store.loadApproval(RUN, "ap-1"))
        assertEquals(requested, store.loadRun(RUN)!!.run.version)
        assertTrue(expected.permits(binding, decidedAt))
        listOf(
            binding.withArgumentsHash(canonicalArgumentsHash(buildJsonObject { put("hotel", "hotel-1"); put("price", 260) })),
            binding.withPrincipal("bob"),
            binding.withTenant("other-tenant"),
            binding.withDomainVersion("quote-7@4"),
            binding.withToolName("cancel_booking"),
            binding.withStep(StepKey(book.id, book.version + 1)),
            binding.withRunId("another-run"),
        ).forEach { assertFalse(expected.permits(it, decidedAt), "must not permit $it") }
        assertFalse(expected.permits(binding, expiresAt))
    }

    @Test
    public fun `a decider the approver rule refuses leaves the approval pending`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        val asked = mutableListOf<Pair<ApprovalRecord, String>>()
        val managersOnly: suspend (ApprovalRecord, String) -> Boolean = { approval, decider ->
            asked += approval to decider
            decider.startsWith("manager-")
        }

        val refused = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "intern", approvers = managersOnly) }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(ApprovalState.Pending, store.loadApproval(RUN, "ap-1")!!.state)
        assertEquals(ApprovalState.Pending, second.loadApproval(RUN, "ap-1")!!.state)
        assertEquals(listOf("ap-1" to "intern"), asked.map { it.first.approvalId to it.second })
        assertEquals(binding, asked.single().first.binding)
        val decided = store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "manager-bob", approvers = managersOnly)
        assertEquals(ApprovalState.Approved, decided!!.state)
        assertEquals("manager-bob", second.loadApproval(RUN, "ap-1")!!.decidedBy)
    }

    @Test
    public fun `a decided approval cannot be decided again`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        val denied = store.decideApproval(RUN, "ap-1", approved = false, decidedBy = "alice")

        val approveAfterDeny = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "mallory") }
        val denyAgain = conflictOf { store.decideApproval(RUN, "ap-1", approved = false, decidedBy = "alice") }

        assertEquals(ApprovalState.Denied, denied!!.state)
        listOf(approveAfterDeny, denyAgain).forEach {
            assertEquals(ExecutionConflictReason.ApprovalDecided, it.reason)
            assertEquals("ap-1", it.approvalId)
        }
        assertEquals(denied, store.loadApproval(RUN, "ap-1"))
        assertFalse(denied.permits(binding, clock.instant()))
    }

    @Test
    public fun `approving after expiry fails and the approval stays expired`(): Unit = runBlocking {
        val expiresAt = inTenMinutes()
        store.requestApproval(RUN, "ap-1", binding, expiresAt, newRun())
        clock.set(expiresAt)
        assertEquals(ApprovalState.Expired, store.loadApproval(RUN, "ap-1")!!.state)

        val approveLate = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice") }
        clock.set(expiresAt.minusSeconds(60))
        val approveWithLaggingClock = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice") }
        val denyLate = conflictOf { store.decideApproval(RUN, "ap-1", approved = false, decidedBy = "alice") }

        listOf(approveLate, approveWithLaggingClock, denyLate).forEach {
            assertEquals(ExecutionConflictReason.ApprovalExpired, it.reason, it.message)
        }
        assertEquals(ApprovalRecord("ap-1", binding, expiresAt, ApprovalState.Expired, null, null), store.loadApproval(RUN, "ap-1"))
    }

    @Test
    public fun `an approval of a finished run cannot be decided`(): Unit = runBlocking {
        val expiresAt = inTenMinutes()
        val requested = store.requestApproval(RUN, "ap-1", binding, expiresAt, newRun())
        val finished = store.saveRun(RUN, RunStatus.Finished, state("done"), requested)

        val approve = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice") }
        val deny = conflictOf { store.decideApproval(RUN, "ap-1", approved = false, decidedBy = "alice") }

        listOf(approve, deny).forEach {
            assertEquals(ExecutionConflictReason.RunFinished, it.reason, it.message)
            assertEquals("ap-1", it.approvalId)
        }
        assertEquals(ApprovalRecord("ap-1", binding, expiresAt, ApprovalState.Pending, null, null), store.loadApproval(RUN, "ap-1"))
        assertEquals(RunSnapshot(RUN, RunStatus.Finished, state("done"), finished), store.loadRun(RUN)!!.run)
        assertNull(store.decideApproval(RUN, "missing", approved = true, decidedBy = "alice"))
    }

    @Test
    public fun `deciding an unknown approval returns null`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())

        assertNull(store.decideApproval(RUN, "missing", approved = true, decidedBy = "alice"))
        assertNull(store.decideApproval("another-run", "ap-1", approved = true, decidedBy = "alice"))
        assertEquals(ApprovalState.Pending, store.loadApproval(RUN, "ap-1")!!.state)
    }

    @Test
    public fun `approving with changed arguments keeps the requested binding and permits only the changed call`(): Unit = runBlocking {
        val expiresAt = inTenMinutes()
        val requested = store.requestApproval(RUN, "ap-1", binding, expiresAt, newRun())
        clock.advance(Duration.ofMinutes(2))
        val decidedAt = clock.instant()

        val approved = store.approveWithArguments(RUN, "ap-1", changed, decidedBy = "alice")

        val expected = ApprovalRecord("ap-1", binding, expiresAt, ApprovalState.Approved, "alice", decidedAt).withEditedArguments(changed)
        assertEquals(expected, approved)
        assertEquals(expected, second.loadApproval(RUN, "ap-1"))
        assertEquals(listOf(expected), second.loadRun(RUN)!!.approvals)
        assertEquals(requested, store.loadRun(RUN)!!.run.version)
        val edited = binding.withArgumentsHash(canonicalArgumentsHash(changed))
        assertEquals(edited, expected.approvedBinding)
        assertTrue(expected.permits(edited, decidedAt))
        assertFalse(expected.permits(binding, decidedAt), "an approval with changed arguments must not permit the requested ones")
        assertFalse(expected.permits(edited, expiresAt))
    }

    @Test
    public fun `changed arguments are a decision, recorded once, never after expiry, never on a finished run`(): Unit = runBlocking {
        var version = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        version = store.requestApproval(RUN, "ap-2", binding.withStep(search), inTenMinutes(), version)
        store.approveWithArguments(RUN, "ap-1", changed, decidedBy = "alice")

        val again = conflictOf { store.approveWithArguments(RUN, "ap-1", json("hotel" to "hotel-3", "price" to 240), decidedBy = "bob") }
        val denyAfter = conflictOf { store.decideApproval(RUN, "ap-1", approved = false, decidedBy = "bob") }
        listOf(again, denyAfter).forEach { assertEquals(ExecutionConflictReason.ApprovalDecided, it.reason, it.message) }
        assertEquals(changed, store.loadApproval(RUN, "ap-1")!!.editedArguments)
        assertEquals("alice", store.loadApproval(RUN, "ap-1")!!.decidedBy)
        assertNull(store.approveWithArguments(RUN, "missing", changed, decidedBy = "alice"))

        clock.advance(Duration.ofMinutes(11))
        val late = conflictOf { store.approveWithArguments(RUN, "ap-2", changed, decidedBy = "alice") }
        assertEquals(ExecutionConflictReason.ApprovalExpired, late.reason)
        assertEquals(ApprovalState.Expired, store.loadApproval(RUN, "ap-2")!!.state)
        assertNull(store.loadApproval(RUN, "ap-2")!!.editedArguments)

        val other = store.saveRun("run-2", RunStatus.Running, state("other"), RunSnapshot.NO_VERSION)
        val waiting = store.requestApproval("run-2", "ap-1", binding.withRunId("run-2"), inTenMinutes(), other)
        store.saveRun("run-2", RunStatus.Finished, state("done"), waiting)
        val finished = conflictOf { store.approveWithArguments("run-2", "ap-1", changed, decidedBy = "alice") }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertEquals(ApprovalState.Pending, store.loadApproval("run-2", "ap-1")!!.state)
        assertNull(store.loadApproval("run-2", "ap-1")!!.editedArguments)
    }

    @Test
    public fun `each approval gets a reference of its own that names it and reveals nothing about it`(): Unit = runBlocking {
        var version = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        version = store.requestApproval(RUN, "ap-2", binding, inTenMinutes(), version)

        val first = store.approvalReference(RUN, "ap-1")
        val second = store.approvalReference(RUN, "ap-2")

        if (first == null) {
            assertNull(second, "a store that issues references issues one for every approval")
            assertNull(store.approvalByReference("any"))
            return@runBlocking
        }
        val other = second ?: fail("a store that issues references issues one for every approval")
        assertTrue(first != other, "two approvals share the reference $first")
        for (reference in listOf(first, other)) {
            assertTrue(reference.length in 32..128 && reference.all { it.isLetterOrDigit() || it == '-' || it == '_' }, reference)
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(reference), Charsets.UTF_8) }.getOrDefault("")
            for (secret in listOf(RUN, "ap-1", "ap-2", book.id, binding.toolName, binding.principal, binding.tenant, binding.argumentsHash)) {
                assertFalse(secret in reference || secret in decoded, "reference $reference reveals $secret")
            }
        }
        assertEquals(store.loadApproval(RUN, "ap-1"), store.approvalByReference(first))
        assertEquals(store.loadApproval(RUN, "ap-2"), store.approvalByReference(other))
    }

    @Test
    public fun `a reference names its approval on every instance and after a decision, and an unknown one names none`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        val reference = store.approvalReference(RUN, "ap-1") ?: return@runBlocking

        store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "manager-bob")

        assertEquals(reference, second.approvalReference(RUN, "ap-1"))
        assertEquals(store.loadApproval(RUN, "ap-1"), second.approvalByReference(reference))
        assertEquals(ApprovalState.Approved, store.approvalByReference(reference)!!.state)
        assertNull(store.approvalReference(RUN, "ap-9"))
        assertNull(store.approvalReference("run-9", "ap-1"))
        assertNull(store.approvalByReference(reference.dropLast(1) + if (reference.last() == 'A') "B" else "A"))
        assertNull(store.approvalByReference(""))
    }

    @Test
    public fun `listing approvals pages through unfinished runs by expiry, in every state, an expired one read as expired`(): Unit = runBlocking {
        val at = clock.instant()
        fun minutes(count: Long): Instant = at.plus(Duration.ofMinutes(count))
        fun bound(run: String, principal: String = "alice", tenant: String = "acme") =
            binding.withRunId(run).withPrincipal(principal).withTenant(tenant)
        var r1 = store.saveRun("r1", RunStatus.Waiting, state("r1"), RunSnapshot.NO_VERSION)
        r1 = store.requestApproval("r1", "ap-b", bound("r1"), minutes(30), r1)
        r1 = store.requestApproval("r1", "ap-a", bound("r1", principal = "bob"), minutes(10), r1)
        var r2 = store.saveRun("r2", RunStatus.Running, state("r2"), RunSnapshot.NO_VERSION)
        r2 = store.requestApproval("r2", "ap-c", bound("r2", tenant = "globex"), minutes(10), r2)
        r2 = store.requestApproval("r2", "ap-d", bound("r2"), minutes(5), r2)
        var r3 = store.saveRun("r3", RunStatus.Waiting, state("r3"), RunSnapshot.NO_VERSION)
        r3 = store.requestApproval("r3", "ap-e", bound("r3"), minutes(1), r3)
        store.saveRun("r3", RunStatus.Finished, state("r3 done"), r3)
        store.decideApproval("r1", "ap-a", approved = false, decidedBy = "carol")
        clock.advance(Duration.ofMinutes(6))

        val first = store.listApprovals(limit = 2)
        val rest = second.listApprovals(limit = 10, after = first.last())

        assertEquals(listOf("ap-d", "ap-a"), first.map { it.approvalId })
        assertEquals(listOf("ap-c", "ap-b"), rest.map { it.approvalId })
        assertEquals(ApprovalState.Expired, first[0].state)
        assertEquals(store.loadApproval("r2", "ap-d"), first[0])
        assertEquals(ApprovalState.Denied, first[1].state)
        assertEquals("carol", first[1].decidedBy)
        assertEquals(listOf(ApprovalState.Pending, ApprovalState.Pending), rest.map { it.state })
        assertEquals(emptyList<ApprovalRecord>(), store.listApprovals(limit = 10, after = rest.last()))
    }

    @Test
    public fun `listing approvals narrows by run, tenant, principal and expiry, each filter given`(): Unit = runBlocking {
        val at = clock.instant()
        fun minutes(count: Long): Instant = at.plus(Duration.ofMinutes(count))
        fun bound(run: String, principal: String = "alice", tenant: String = "acme") =
            binding.withRunId(run).withPrincipal(principal).withTenant(tenant)
        var r1 = store.saveRun("r1", RunStatus.Waiting, state("r1"), RunSnapshot.NO_VERSION)
        r1 = store.requestApproval("r1", "ap-1", bound("r1"), minutes(10), r1)
        store.requestApproval("r1", "ap-2", bound("r1", principal = "bob"), minutes(20), r1)
        val r2 = store.saveRun("r2", RunStatus.Waiting, state("r2"), RunSnapshot.NO_VERSION)
        store.requestApproval("r2", "ap-3", bound("r2", tenant = "globex"), minutes(30), r2)

        fun ids(records: List<ApprovalRecord>): List<String> = records.map { it.approvalId }
        assertEquals(listOf("ap-1", "ap-2"), ids(store.listApprovals(limit = 10, runId = "r1")))
        assertEquals(listOf("ap-3"), ids(store.listApprovals(limit = 10, tenant = "globex")))
        assertEquals(listOf("ap-2"), ids(store.listApprovals(limit = 10, principal = "bob")))
        assertEquals(listOf("ap-1", "ap-2"), ids(store.listApprovals(limit = 10, expiresBefore = minutes(25))))
        assertEquals(listOf("ap-1"), ids(store.listApprovals(limit = 10, tenant = "acme", principal = "alice", expiresBefore = minutes(15))))
        assertEquals(emptyList<String>(), ids(store.listApprovals(limit = 10, runId = "r2", tenant = "acme")))
        assertEquals(emptyList<String>(), ids(store.listApprovals(limit = 10, runId = "missing")))
        rejects { store.listApprovals(limit = 0) }
    }

    @Test
    public fun `listing resumable runs pages through running and waiting runs only`(): Unit = runBlocking {
        val r1 = store.saveRun("r1", RunStatus.Running, state("r1"), RunSnapshot.NO_VERSION)
        val r2 = store.saveRun("r2", RunStatus.Waiting, state("r2"), RunSnapshot.NO_VERSION)
        store.saveRun("r3", RunStatus.Finished, state("r3"), RunSnapshot.NO_VERSION)
        val r4 = store.saveRun("r4", RunStatus.Running, state("r4"), RunSnapshot.NO_VERSION)
        val r5Created = store.saveRun("r5", RunStatus.Running, state("r5"), RunSnapshot.NO_VERSION)
        store.saveRun("r5", RunStatus.Finished, state("r5 done"), r5Created)
        val r6 = store.saveRun("r6", RunStatus.Waiting, state("r6"), RunSnapshot.NO_VERSION)

        val first = store.listResumableRuns(limit = 2)
        val next = store.listResumableRuns(limit = 2, afterRunId = first.last().runId)
        val last = store.listResumableRuns(limit = 2, afterRunId = next.last().runId)

        assertEquals(
            listOf(RunSnapshot("r1", RunStatus.Running, state("r1"), r1), RunSnapshot("r2", RunStatus.Waiting, state("r2"), r2)),
            first,
        )
        assertEquals(
            listOf(RunSnapshot("r4", RunStatus.Running, state("r4"), r4), RunSnapshot("r6", RunStatus.Waiting, state("r6"), r6)),
            next,
        )
        assertEquals(emptyList<RunSnapshot>(), last)
    }

    @Test
    public fun `the whole text a tool returned is read by its step, and the same end recorded again changes nothing`(): Unit = runBlocking {
        val whole = "a line of the timetable\n".repeat(5_000)
        fun end(text: String) = buildJsonObject {
            put("v", 1)
            put("outcome", "completed")
            put("text", text.take(100))
            putJsonObject("full") {
                put("length", text.length)
                put("sha256", MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) })
                put("text", text)
            }
        }
        val started = store.startStep(RUN, book, intent, newRun())
        val booked = store.completeStep(RUN, book, end(whole), started)
        val failed = store.failStep(RUN, search, end("no $whole"), booked)

        val restarted = openSameStorage(clock)
        val refuses = codeOf { restarted.stepOutput(RUN, book) } == "KAIT-E251"
        if (refuses) {
            assertEquals("KAIT-E251", codeOf { restarted.stepOutput(RUN, search) })
        } else {
            assertEquals(whole, restarted.stepOutput(RUN, book))
            assertEquals("no $whole", restarted.stepOutput(RUN, search))
        }
        val steps = restarted.loadRun(RUN)!!.steps.associateBy { it.step }
        assertEquals(JsonPrimitive(whole.take(100)), ((steps[book] as StepRecord.Completed).result as JsonObject)["text"])
        assertEquals(JsonPrimitive("no $whole".take(100)), ((steps[search] as StepRecord.Failed).error as JsonObject)["text"])

        assertEquals(booked, restarted.completeStep(RUN, book, end(whole), started))
        assertEquals(failed, restarted.failStep(RUN, search, end("no $whole"), booked))
        val other = conflictOf { restarted.completeStep(RUN, book, end(whole + "one more"), failed) }
        assertEquals(ExecutionConflictReason.StepCompleted, other.reason)
        if (!refuses) assertEquals(whole, restarted.stepOutput(RUN, book))
    }

    @Test
    public fun `a step without a whole text, an unknown step and an unknown run have none to read`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())
        assertNull(store.stepOutput(RUN, book))
        store.completeStep(RUN, book, result, started)

        assertNull(store.stepOutput(RUN, book))
        assertNull(store.stepOutput(RUN, StepKey("never", 1)))
        assertNull(store.stepOutput(RUN, StepKey(book.id, book.version + 1)))
        assertNull(store.stepOutput("never-saved", book))
    }

    @Test
    public fun `listing runs pages through all of them, finished ones too, and each filter narrows the list`(): Unit = runBlocking {
        fun ids(runs: List<RunSnapshot>): List<String> = runs.map { it.runId }
        // A store that cannot list its runs says so whatever it is asked: an empty list would read as "there is none".
        if (codeOf { store.listRuns(limit = 1) } == "KAIT-E245") {
            assertEquals("KAIT-E245", codeOf { store.listRuns(limit = 10, status = RunStatus.Finished) })
            assertEquals("KAIT-E245", codeOf { store.listRuns(limit = 10, idempotencyKey = "order-7") })
            return@runBlocking
        }
        suspend fun paid(runId: String, status: RunStatus, vararg keys: String): Long {
            var version = store.saveRun(runId, RunStatus.Running, state(runId), RunSnapshot.NO_VERSION)
            keys.forEachIndexed { at, key -> version = store.startStep(runId, StepKey("pay-$at", 1), json("tool" to "pay", "idempotencyKey" to key), version) }
            return store.saveRun(runId, status, state("$runId saved"), version)
        }
        val r1 = paid("r1", RunStatus.Finished, "order-7", "order-8")
        val r2 = paid("r2", RunStatus.Waiting)
        paid("r3", RunStatus.Running, "order-7", "order-7")
        paid("r4", RunStatus.Finished, "order-70")

        val first = store.listRuns(limit = 2)
        assertEquals(
            listOf(RunSnapshot("r1", RunStatus.Finished, state("r1 saved"), r1), RunSnapshot("r2", RunStatus.Waiting, state("r2 saved"), r2)),
            first,
        )
        assertEquals(listOf("r3", "r4"), ids(store.listRuns(limit = 2, afterRunId = first.last().runId)))
        assertEquals(emptyList<String>(), ids(store.listRuns(limit = 2, afterRunId = "r4")))
        assertEquals(listOf("r1", "r4"), ids(store.listRuns(limit = 10, status = RunStatus.Finished)))
        assertEquals(listOf("r2"), ids(store.listRuns(limit = 10, status = RunStatus.Waiting)))
        assertEquals(listOf("r1", "r3"), ids(store.listRuns(limit = 10, idempotencyKey = "order-7")))
        assertEquals(listOf("r1"), ids(store.listRuns(limit = 1, idempotencyKey = "order-7")))
        assertEquals(listOf("r3"), ids(store.listRuns(limit = 10, afterRunId = "r1", idempotencyKey = "order-7")))
        assertEquals(listOf("r3"), ids(store.listRuns(limit = 10, status = RunStatus.Running, idempotencyKey = "order-7")))
        assertEquals(emptyList<String>(), ids(store.listRuns(limit = 10, idempotencyKey = "order")))
        rejects { store.listRuns(limit = 0) }
        rejects { store.listRuns(limit = 10, idempotencyKey = "order\u0000") }
    }

    @Test
    public fun `a started step holds what its call counts, and its end moves that to used or drops it`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        assertEquals(LimitTotal(0, 0), store.limitTotal("refunds/customer-1"))

        val held = store.startStep(RUN, book, counting(100, "refunds/customer-1" to 60), newRun())
        assertEquals(LimitTotal(0, 60), openSameStorage(clock).limitTotal("refunds/customer-1"))
        val used = store.completeStep(RUN, book, result, held)
        assertEquals(LimitTotal(60, 0), store.limitTotal("refunds/customer-1"))

        val again = store.startStep(RUN, search, counting(100, "refunds/customer-1" to 40), used)
        assertEquals(LimitTotal(60, 40), store.limitTotal("refunds/customer-1"))
        store.failStep(RUN, search, error, again)
        assertEquals(LimitTotal(60, 0), store.limitTotal("refunds/customer-1"))
        assertEquals(LimitTotal(0, 0), store.limitTotal("refunds/customer-2"))
    }

    @Test
    public fun `a step whose outcome is unknown keeps its hold until it is reconciled, which settles it once`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val first = store.startStep(RUN, book, counting(100, "refunds" to 60), newRun())
        val second = store.startStep(RUN, search, counting(100, "refunds" to 30), first)
        val saved = store.saveRun(RUN, RunStatus.Waiting, state("somebody has to look"), second)

        val restarted = openSameStorage(clock)
        assertEquals(LimitTotal(0, 90), restarted.limitTotal("refunds"))

        val completed = restarted.completeStep(RUN, book, result, saved)
        assertEquals(completed, restarted.completeStep(RUN, book, result, saved))
        assertEquals(LimitTotal(60, 30), store.limitTotal("refunds"))
        val failed = restarted.failStep(RUN, search, error, completed)
        assertEquals(failed, restarted.failStep(RUN, search, error, completed))
        assertEquals(LimitTotal(60, 0), store.limitTotal("refunds"))
    }

    @Test
    public fun `a start that would take a total over its limit is refused, and neither recorded nor held`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val held = store.startStep(RUN, book, counting(100, "refunds" to 60), newRun())

        val refused = conflictOf { store.startStep(RUN, search, counting(100, "tickets" to 1, "refunds" to 41), held) }

        assertEquals(ExecutionConflictReason.LimitReached, refused.reason)
        assertEquals(RunOutcome.Rejected, refused.outcome)
        assertFalse("refunds" in refused.message!!, "a key may name a customer, so the message does not hold it: ${refused.message}")
        assertEquals(LimitTotal(0, 60), store.limitTotal("refunds"))
        assertEquals(LimitTotal(0, 0), store.limitTotal("tickets"))
        val stored = store.loadRun(RUN)!!
        assertEquals(held, stored.run.version)
        assertEquals(listOf(book), stored.steps.map { it.step })
        store.startStep(RUN, search, counting(100, "tickets" to 1, "refunds" to 40), held)
        assertEquals(LimitTotal(0, 100), store.limitTotal("refunds"))
        assertEquals(LimitTotal(0, 1), store.limitTotal("tickets"))
    }

    @Test
    public fun `a call a person let go over its limit is held, and later calls without a person are refused`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val used = store.completeStep(RUN, book, result, store.startStep(RUN, book, counting(100, "refunds" to 90), newRun()))
        val approved = JsonObject(counting(null, "refunds" to 60) + ("approvalId" to JsonPrimitive("ap-1")))

        val over = store.startStep(RUN, search, approved, used)
        assertEquals(LimitTotal(90, 60), store.limitTotal("refunds"))
        val refused = conflictOf { store.startStep(RUN, StepKey("small", 1), counting(100, "refunds" to 1), over) }
        assertEquals(ExecutionConflictReason.LimitReached, refused.reason)
        store.completeStep(RUN, search, result, over)
        assertEquals(LimitTotal(150, 0), store.limitTotal("refunds"))
    }

    @Test
    public fun `a list of limits that cannot be counted is refused before anything changes`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val version = newRun()

        rejects { store.startStep(RUN, book, counting(100, "refunds" to -1), version) }
        rejects { store.startStep(RUN, book, counting(100, "refunds" to 1.5), version) }
        rejects { store.startStep(RUN, book, counting(100, "refunds" to (1L shl 53) + 1), version) }
        rejects { store.startStep(RUN, book, counting(-1, "refunds" to 1), version) }
        rejects { store.startStep(RUN, book, counting(100, "refunds" to 1, "refunds" to 1), version) }
        rejects { store.startStep(RUN, book, counting(100, " " to 1), version) }
        rejects { store.startStep(RUN, book, counting(null, "refunds" to 1), version) }

        assertEquals(StoredRun(RunSnapshot(RUN, RunStatus.Running, state("created"), version), emptyList(), emptyList()), store.loadRun(RUN))
        assertEquals(LimitTotal(0, 0), store.limitTotal("refunds"))
        store.startStep(RUN, book, buildJsonObject { putJsonArray("limits") { add("an application's own field") } }, version)
    }

    @Test
    public fun `concurrent starts of eight runs under one limit from two store instances never hold more than it`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val runs = (0 until WRITERS).map { "run-$it" to store.saveRun("run-$it", RunStatus.Running, state("created"), RunSnapshot.NO_VERSION) }

        val outcomes = race { writer, store ->
            val (runId, version) = runs[writer]
            started { store.startStep(runId, book, counting(100, "refunds" to 30), version) }
        }

        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            assertEquals(ExecutionConflictReason.LimitReached, conflictIn(outcome).reason)
        }
        assertEquals(3, outcomes.count { it.second.isSuccess })
        assertEquals(LimitTotal(0, 90), store.limitTotal("refunds"))
        val ended = race { writer, store ->
            outcomes[writer].second.getOrNull()?.let { version -> started { store.completeStep("run-$writer", book, result, version) } }
        }
        ended.forEach { it.second.getOrThrow() }
        assertEquals(LimitTotal(90, 0), second.limitTotal("refunds"))
    }

    @Test
    public fun `what was spent is added to a total beside what steps hold, and 0 only reads it`(): Unit = runBlocking {
        if (!adds()) return@runBlocking
        assertEquals(LimitTotal(0, 0), store.addToLimitTotal("tokens", 0))
        assertEquals(LimitTotal(700, 0), store.addToLimitTotal("tokens", 700))
        assertEquals(LimitTotal(1_000, 0), openSameStorage(clock).addToLimitTotal("tokens", 300))
        assertEquals(LimitTotal(0, 0), store.addToLimitTotal("tokens/other", 0))

        store.addToLimitTotal("tokens", (1L shl 53) - 1)
        assertEquals(LimitTotal(1L shl 53, 0), store.addToLimitTotal("tokens", 0))

        rejects { store.addToLimitTotal("tokens/other", -1) }
        rejects { store.addToLimitTotal("tokens/other", (1L shl 53) + 1) }
        rejects { store.addToLimitTotal(" ", 1) }
        rejects { store.addToLimitTotal("k".repeat(513), 0) }
        rejects { store.addToLimitTotal("tokens\u0000", 1) }
        assertEquals(LimitTotal(0, 0), store.addToLimitTotal("tokens/other", 0))
        if (!counts()) return@runBlocking
        store.startStep(RUN, book, counting(100, "tokens/other" to 60), newRun())
        assertEquals(LimitTotal(5, 60), store.addToLimitTotal("tokens/other", 5))
        assertEquals(LimitTotal(5, 60), store.limitTotal("tokens/other"))
    }

    @Test
    public fun `what eight writers add to one total from two store instances is all in it`(): Unit = runBlocking {
        if (!adds()) return@runBlocking
        race { _, store -> repeat(5) { store.addToLimitTotal("tokens", 7) } }.forEach { it.second.getOrThrow() }
        assertEquals(LimitTotal(WRITERS * 5 * 7L, 0), store.addToLimitTotal("tokens", 0))
    }

    @Test
    public fun `a run removed with a step that has no end leaves what the step held as used`(): Unit = runBlocking {
        if (!counts()) return@runBlocking
        val completed = store.completeStep(RUN, book, result, store.startStep(RUN, book, counting(100, "refunds" to 10), newRun()))
        val open = store.startStep(RUN, search, counting(100, "refunds" to 60), completed)
        store.saveRun(RUN, RunStatus.Finished, state("given up"), open)
        assertEquals(LimitTotal(10, 60), store.limitTotal("refunds"))
        if (!removeFinishedRun(store, RUN)) return@runBlocking

        assertNull(store.loadRun(RUN))
        assertEquals(LimitTotal(70, 0), store.limitTotal("refunds"))
    }

    @Test
    public fun `a note is kept with the decision it was given with, on every instance, and in no event`(): Unit = runBlocking {
        var version = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        if (!keepsNotes()) return@runBlocking
        version = store.requestApproval(RUN, "ap-2", binding.withStep(search), inTenMinutes(), version)
        version = store.requestApproval(RUN, "ap-3", binding.withStep(StepKey("pay", 1)), inTenMinutes(), version)

        val approved = store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice", note = NOTE)
        val changedCall = store.decideApproval(RUN, "ap-2", approved = true, decidedBy = "alice", note = NOTE, arguments = changed)
        val denied = store.decideApproval(RUN, "ap-3", approved = false, decidedBy = "bob", note = NOTE)

        assertEquals(listOf(NOTE, NOTE, NOTE), listOf(approved, changedCall, denied).map { it!!.note })
        assertEquals(listOf(ApprovalState.Approved, ApprovalState.Approved, ApprovalState.Denied), listOf(approved, changedCall, denied).map { it!!.state })
        assertEquals(changed, changedCall!!.editedArguments)
        assertEquals(listOf(approved, changedCall, denied), second.loadRun(RUN)!!.approvals)
        assertEquals(approved, second.loadApproval(RUN, "ap-1"))
        assertEquals(version, second.loadRun(RUN)!!.run.version)
        assertFalse(NOTE in recordOf(RUN).toString(), "no event may hold a note")
    }

    @Test
    public fun `a decision with a note is final like any other, and a refused one keeps no note`(): Unit = runBlocking {
        val requested = store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        if (!keepsNotes()) return@runBlocking
        store.requestApproval(RUN, "ap-2", binding.withStep(search), inTenMinutes(), requested)
        store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice")

        val again = conflictOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice", note = NOTE) }
        assertEquals(ExecutionConflictReason.ApprovalDecided, again.reason)
        assertNull(store.loadApproval(RUN, "ap-1")!!.note)
        assertNull(store.decideApproval(RUN, "missing", approved = true, decidedBy = "alice", note = NOTE))

        clock.advance(Duration.ofMinutes(11))
        val late = conflictOf { store.decideApproval(RUN, "ap-2", approved = true, decidedBy = "alice", note = NOTE) }
        assertEquals(ExecutionConflictReason.ApprovalExpired, late.reason)
        assertNull(store.loadApproval(RUN, "ap-2")!!.note)
    }

    @Test
    public fun `a note that is blank, too long or holds a control character decides nothing`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())
        if (!keepsNotes()) return@runBlocking

        listOf("", "  ", "x".repeat(ApprovalRecord.MAX_NOTE_LENGTH + 1), "two\nlines", "nul\u0000").forEach { note ->
            rejects { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice", note = note) }
        }
        assertEquals(ApprovalState.Pending, store.loadApproval(RUN, "ap-1")!!.state)

        val longest = "x".repeat(ApprovalRecord.MAX_NOTE_LENGTH)
        assertEquals(longest, store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice", note = longest)!!.note)
    }

    @Test
    public fun `a request to stop is kept beside the run, leaves its version alone, and asking again returns the first`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val version = newRun()
        assertNull(stops.stopRequest(RUN))

        val asked = stops.requestStop(RUN, by = STOP_ASKER, reason = WHY)
        clock.advance(Duration.ofMinutes(1))
        val again = stops.requestStop(RUN, by = STOP_OTHER, reason = "another reason")
        val softer = stops.requestStop(RUN, by = STOP_OTHER, resumable = true)

        assertEquals(StopRequest(asked.id, STOP_ASKER, WHY, false, clock.instant().minus(Duration.ofMinutes(1)), false), asked)
        assertEquals(listOf(asked, asked), listOf(again, softer))
        assertEquals(asked, (second as RunStops).stopRequest(RUN))
        assertEquals(RunSnapshot(RUN, RunStatus.Running, state("created"), version), store.loadRun(RUN)!!.run)
        store.saveRun(RUN, RunStatus.Running, state("going on"), version)
        assertEndings("finish")
        listOf(STOP_ASKER, STOP_OTHER, WHY, asked.id).forEach { assertFalse(it in recordOf(RUN).toString(), "no event may hold $it") }
    }

    @Test
    public fun `a request that finishes the run replaces a resumable one, and a resumable one that was seen gives way to a new one`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val version = newRun()

        val first = stops.requestStop(RUN, by = STOP_ASKER, resumable = true)
        assertEquals(first, stops.requestStop(RUN, by = STOP_OTHER, resumable = true))
        val saved = store.saveRun(RUN, RunStatus.Running, stoppedState(first), version)
        assertEquals(first.withSeen(true), stops.stopRequest(RUN))
        val next = stops.requestStop(RUN, by = STOP_OTHER, resumable = true)
        val finish = stops.requestStop(RUN, by = STOP_ASKER, reason = WHY)

        assertEquals(3, setOf(first.id, next.id, finish.id).size)
        assertEquals(listOf(true, true, false), listOf(first, next, finish).map { it.resumable })
        assertFalse(finish.seen || next.seen, "a new request was seen by nobody")
        assertEquals(finish, (second as RunStops).stopRequest(RUN))
        store.saveRun(RUN, RunStatus.Running, stoppedState(finish), saved)
        assertEquals(finish.withSeen(true), stops.requestStop(RUN, by = STOP_OTHER, resumable = true))
        assertEndings("resumable", "resumable", "finish")
    }

    @Test
    public fun `no step starts once a stop is requested, while a started step and a read record their end`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val started = store.startStep(RUN, book, intent, newRun())
        stops.requestStop(RUN, by = STOP_ASKER)

        val refused = conflictOf { store.startStep(RUN, search, counting(100, "refunds" to 60), started) }

        assertEquals(ExecutionConflictReason.StopRequested, refused.reason)
        assertEquals(RunOutcome.Rejected, refused.outcome)
        assertEquals(search, refused.step)
        assertEquals(started, store.loadRun(RUN)!!.run.version, "a refused start changes nothing")
        assertEquals(listOf(book), store.loadRun(RUN)!!.steps.map { it.step })
        if (counts()) assertEquals(LimitTotal(0, 0), store.limitTotal("refunds"))
        val unknown = conflictOf { store.startStep(RUN, book, intent, started) }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason, "a started step still says so")
        val completed = store.completeStep(RUN, book, result, started)
        val read = store.completeStep(RUN, StepKey("look", 1), result, completed)
        val state = store.saveRun(RUN, RunStatus.Running, stoppedState(stops.stopRequest(RUN)!!), read)
        val afterSeen = conflictOf { store.startStep(RUN, search, intent, state) }
        assertEquals(ExecutionConflictReason.StopRequested, afterSeen.reason, "a request that finishes the run is never over")
    }

    @Test
    public fun `a resumable request lets steps start again once a save has seen it, by its id or by waiting`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val named = stops.run { newRun().also { requestStop(RUN, by = STOP_ASKER, resumable = true) } }
        val other = store.saveRun(RUN, RunStatus.Running, stoppedState(stops.stopRequest(RUN)!!.withId("another-id")), named)
        assertFalse(stops.stopRequest(RUN)!!.seen, "a save that names another request has not seen this one")
        assertEquals(ExecutionConflictReason.StopRequested, conflictOf { store.startStep(RUN, book, intent, other) }.reason)
        val seen = store.saveRun(RUN, RunStatus.Running, stoppedState(stops.stopRequest(RUN)!!), other)
        val started = store.completeStep(RUN, book, result, store.startStep(RUN, book, intent, seen))

        val next = stops.requestStop(RUN, by = STOP_ASKER, resumable = true)
        assertFalse(next.seen)
        assertEquals(ExecutionConflictReason.StopRequested, conflictOf { store.startStep(RUN, search, intent, started) }.reason)
        val waiting = store.saveRun(RUN, RunStatus.Waiting, state("at rest"), started)
        assertEquals(next.withSeen(true), stops.stopRequest(RUN))
        store.startStep(RUN, search, intent, store.saveRun(RUN, RunStatus.Running, state("again"), waiting))
    }

    @Test
    public fun `a waiting run is at rest, so it has seen a resumable request at once, and one that finishes it is not seen by waiting`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val waiting = store.saveRun(RUN, RunStatus.Waiting, state("asked"), newRun())

        val resumable = stops.requestStop(RUN, by = STOP_ASKER, resumable = true)
        val finish = stops.requestStop(RUN, by = STOP_ASKER)

        assertTrue(resumable.seen)
        assertFalse(finish.seen)
        val saved = store.saveRun(RUN, RunStatus.Waiting, state("still asked"), waiting)
        assertFalse(stops.stopRequest(RUN)!!.seen)
        assertEquals(ExecutionConflictReason.StopRequested, conflictOf { store.startStep(RUN, book, intent, saved) }.reason)
        store.saveRun(RUN, RunStatus.Finished, stoppedState(finish), saved)
        assertEquals(finish.withSeen(true), stops.stopRequest(RUN), "the request stays readable once the run is finished")
    }

    @Test
    public fun `a stop of a missing run, of one that finished, or without a proper name or reason is refused`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        assertNull(stops.stopRequest("missing"))
        assertEquals(ExecutionConflictReason.RunNotFound, conflictOf { stops.requestStop("missing", by = STOP_ASKER) }.reason)
        val version = newRun()
        rejects { stops.requestStop(RUN, by = " ") }
        listOf("", " ", "x".repeat(StopRequest.MAX_REASON_LENGTH + 1), "two\nlines", "nul\u0000").forEach { reason ->
            rejects { stops.requestStop(RUN, by = STOP_ASKER, reason = reason) }
        }
        assertNull(stops.stopRequest(RUN))

        store.saveRun(RUN, RunStatus.Finished, state("done"), version)

        assertEquals(ExecutionConflictReason.RunFinished, conflictOf { stops.requestStop(RUN, by = STOP_ASKER) }.reason)
        assertNull(stops.stopRequest(RUN))
        assertEndings()
    }

    @Test
    public fun `a run that finished with a request keeps it, and asking again returns it`(): Unit = runBlocking {
        val stops = store as? RunStops ?: return@runBlocking
        val version = newRun()
        val asked = stops.requestStop(RUN, by = STOP_ASKER, resumable = true)
        store.saveRun(RUN, RunStatus.Finished, state("done"), version)

        assertEquals(asked, stops.requestStop(RUN, by = STOP_OTHER))
        assertEquals(asked, stops.stopRequest(RUN), "a run that finished on its own has not seen the request")
    }

    @Test
    public fun `eight people who ask at once from two store instances get one request`(): Unit = runBlocking {
        if (store !is RunStops) return@runBlocking
        newRun()

        val asked = race { writer, store -> (store as RunStops).requestStop(RUN, by = "person-$writer") }.map { it.second.getOrThrow() }

        assertEquals(1, asked.toSet().size, "every caller gets the request that was stored: $asked")
        assertEndings("finish")
    }

    @Test
    public fun `a step that races a request to stop started before it or was refused`(): Unit = runBlocking {
        if (store !is RunStops) return@runBlocking
        val runs = (0 until WRITERS / 2).map { "run-$it" to store.saveRun("run-$it", RunStatus.Running, state("created"), RunSnapshot.NO_VERSION) }

        val outcomes = race { writer, store ->
            val (runId, version) = runs[writer / 2]
            if (writer % 2 == 0) (store as RunStops).requestStop(runId, by = STOP_ASKER) else started { second.startStep(runId, book, intent, version) }
        }

        outcomes.filter { it.first % 2 == 0 }.forEach { it.second.getOrThrow() }
        outcomes.filter { it.first % 2 == 1 }.forEach { (writer, outcome) ->
            val runId = runs[writer / 2].first
            if (outcome.isFailure) assertEquals(ExecutionConflictReason.StopRequested, conflictIn(outcome).reason)
            assertEquals(outcome.isSuccess, store.loadRun(runId)!!.steps.isNotEmpty())
            val kinds = eventsIn(recordOf(runId)).map { it.getValue("kind").jsonPrimitive.content }
            if (outcome.isSuccess && kinds.isNotEmpty()) {
                assertTrue(kinds.indexOf("step.started") < kinds.indexOf("run.stopRequested"), "the step started after the request: $kinds")
            }
        }
    }

    @Test
    public fun `concurrent run saves on one version from two store instances have exactly one winner`(): Unit = runBlocking {
        val base = newRun()

        val outcomes = race { writer, store -> store.saveRun(RUN, RunStatus.Running, state("writer $writer"), base) }

        val (winner, version) = outcomes.single { it.second.isSuccess }.let { it.first to it.second.getOrThrow() }
        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            val conflict = conflictIn(outcome)
            assertEquals(ExecutionConflictReason.StaleVersion, conflict.reason)
            assertEquals(base, conflict.expectedVersion)
            assertEquals(version, conflict.actualVersion)
        }
        assertEquals(RunSnapshot(RUN, RunStatus.Running, state("writer $winner"), version), store.loadRun(RUN)!!.run)
    }

    @Test
    public fun `concurrent creators of one run from two store instances have exactly one winner`(): Unit = runBlocking {
        val outcomes = race { writer, store -> store.saveRun(RUN, RunStatus.Running, state("writer $writer"), RunSnapshot.NO_VERSION) }

        val (winner, version) = outcomes.single { it.second.isSuccess }.let { it.first to it.second.getOrThrow() }
        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            assertEquals(ExecutionConflictReason.StaleVersion, conflictIn(outcome).reason)
        }
        assertEquals(RunSnapshot(RUN, RunStatus.Running, state("writer $winner"), version), store.loadRun(RUN)!!.run)
    }

    @Test
    public fun `concurrent starts of one step from two store instances record the intent exactly once`(): Unit = runBlocking {
        val base = newRun()

        val outcomes = race { writer, store -> store.startStep(RUN, book, json("writer" to writer), base) }

        val (winner, version) = outcomes.single { it.second.isSuccess }.let { it.first to it.second.getOrThrow() }
        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            val reason = conflictIn(outcome).reason
            assertTrue(reason == ExecutionConflictReason.StaleVersion || reason == ExecutionConflictReason.StepOutcomeUnknown, reason.name)
        }
        assertEquals(listOf(StepRecord.Started(book, json("writer" to winner), version)), store.loadRun(RUN)!!.steps.map { it.startTimeChecked() })
    }

    @Test
    public fun `concurrent writes of different steps at one version have exactly one winner`(): Unit = runBlocking {
        val base = newRun()

        val outcomes = race { writer, store -> store.startStep(RUN, StepKey("step-$writer", 1), intent, base) }

        val (winner, version) = outcomes.single { it.second.isSuccess }.let { it.first to it.second.getOrThrow() }
        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            assertEquals(ExecutionConflictReason.StaleVersion, conflictIn(outcome).reason)
        }
        assertEquals(listOf(StepRecord.Started(StepKey("step-$winner", 1), intent, version)), store.loadRun(RUN)!!.steps.map { it.startTimeChecked() })
    }

    @Test
    public fun `concurrent identical completions from two store instances all return the version that recorded it`(): Unit = runBlocking {
        val started = store.startStep(RUN, book, intent, newRun())

        val outcomes = race { _, store -> store.completeStep(RUN, book, result, started) }

        val versions = outcomes.map { it.second.getOrThrow() }.toSet()
        assertEquals(1, versions.size, "every identical completion returns the one recording version: $versions")
        assertEquals(listOf(StepRecord.Completed(book, intent, result, versions.single())), store.loadRun(RUN)!!.steps)
    }

    @Test
    public fun `concurrent approvers on two store instances - exactly one decision wins`(): Unit = runBlocking {
        store.requestApproval(RUN, "ap-1", binding, inTenMinutes(), newRun())

        val outcomes = race { writer, store ->
            store.decideApproval(RUN, "ap-1", approved = writer % 2 == 0, decidedBy = "approver-$writer")!!
        }

        val winner = outcomes.single { it.second.isSuccess }.second.getOrThrow()
        outcomes.filter { it.second.isFailure }.forEach { (_, outcome) ->
            assertEquals(ExecutionConflictReason.ApprovalDecided, conflictIn(outcome).reason)
        }
        assertEquals(winner, store.loadApproval(RUN, "ap-1"))
        assertEquals(winner, second.loadApproval(RUN, "ap-1"))
    }

    @Test
    public fun `a store reopened over the same storage resumes a run whose third step has an unknown outcome`(): Unit = runBlocking {
        val searchResult = json("hotel" to "hotel-1")
        val quoteResult = json("price" to "240 USD")
        val bookIntent = json("hotel" to "hotel-1", "idempotencyKey" to "intent-42")
        var version = store.saveRun(RUN, RunStatus.Running, state("booking"), RunSnapshot.NO_VERSION)
        version = store.startStep(RUN, StepKey("1-search", 1), json("query" to "Lisbon"), version)
        version = store.completeStep(RUN, StepKey("1-search", 1), searchResult, version)
        version = store.completeStep(RUN, StepKey("2-quote", 1), quoteResult, version)
        version = store.startStep(RUN, StepKey("3-book", 1), bookIntent, version)
        store.saveRun("other-finished", RunStatus.Finished, state("done"), RunSnapshot.NO_VERSION)

        val restarted = openSameStorage(clock)
        val resumable = restarted.listResumableRuns(limit = 10)
        val loaded = restarted.loadRun(RUN)!!
        val restart = conflictOf { restarted.startStep(RUN, StepKey("3-book", 1), bookIntent, version) }

        assertEquals(listOf(RunSnapshot(RUN, RunStatus.Running, state("booking"), version)), resumable)
        assertEquals(searchResult, (loaded.stepRecord(StepKey("1-search", 1)) as StepRecord.Completed).result)
        assertEquals(quoteResult, (loaded.stepRecord(StepKey("2-quote", 1)) as StepRecord.Completed).result)
        assertEquals(listOf(StepRecord.Started(StepKey("3-book", 1), bookIntent, version)), loaded.outcomeUnknown.map { it.startTimeChecked() })
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, restart.reason)

        val reconciled = restarted.completeStep(RUN, StepKey("3-book", 1), json("booking" to "B-1"), version)
        assertEquals(
            StepRecord.Completed(StepKey("3-book", 1), bookIntent, json("booking" to "B-1"), reconciled),
            store.loadRun(RUN)!!.stepRecord(StepKey("3-book", 1)),
        )
    }

    /** Whether the store counts toward the limits of a tool; one that does not refuses every question about a total. */
    private suspend fun counts(): Boolean {
        if (codeOf { store.limitTotal("refunds") } != "KAIT-E249") return true
        assertEquals("KAIT-E249", codeOf { store.limitTotal("tickets") })
        return false
    }

    /** Whether the store counts what was spent; one that does not refuses to add as it refuses to read. */
    private suspend fun adds(): Boolean {
        if (codeOf { store.addToLimitTotal("tokens", 0) } != "KAIT-E249") return true
        assertEquals("KAIT-E249", codeOf { store.addToLimitTotal("tokens", 1) })
        return false
    }

    /** Whether the store keeps the note of a decision on approval ap-1; one that does not refuses and decides nothing. */
    private suspend fun keepsNotes(): Boolean {
        if (codeOf { store.decideApproval(RUN, "missing", approved = true, decidedBy = "alice", note = NOTE) } != "KAIT-E253") return true
        assertEquals("KAIT-E253", codeOf { store.decideApproval(RUN, "ap-1", approved = true, decidedBy = "alice", note = NOTE) })
        assertEquals(ApprovalState.Pending, store.loadApproval(RUN, "ap-1")!!.state)
        return false
    }

    /** The record of run [runId]; empty for a store that keeps none. */
    private suspend fun recordOf(runId: String): JsonObject = (store as? RunRecords)?.runRecord(runId) ?: JsonObject(emptyMap())

    private fun eventsIn(record: JsonObject): List<JsonObject> = record["events"]?.jsonArray?.map { it.jsonObject }.orEmpty()

    /** Checks the endings of the requests to stop in the run's record, oldest first; nothing for a store without records. */
    private suspend fun assertEndings(vararg endings: String) {
        if (store !is RunRecords) return
        val requests = eventsIn(recordOf(RUN)).filter { it.getValue("kind").jsonPrimitive.content == "run.stopRequested" }
        assertEquals(endings.toList(), requests.map { it.getValue("ending").jsonPrimitive.content })
    }

    /** A run's state that says it saw [request]. */
    private fun stoppedState(request: StopRequest): JsonElement = buildJsonObject {
        put("label", "stopped")
        putJsonObject("stop") { put("id", request.id) }
    }

    /** The intent of a tool call that counts [amounts] by key, each toward a limit of [max]. */
    private fun counting(max: Long?, vararg amounts: Pair<String, Number>): JsonObject = buildJsonObject {
        put("v", 1)
        put("tool", "refund")
        putJsonArray("limits") {
            amounts.forEachIndexed { index, (key, amount) ->
                addJsonObject {
                    put("name", "total:refund#${index + 1}")
                    put("key", key)
                    put("amount", amount)
                    put("max", max)
                }
            }
        }
    }

    /** What [change] returns, made again when only the database's own contention refused it. */
    private suspend fun started(change: suspend () -> Long): Long {
        repeat(CONTENDED) {
            try {
                return change()
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StaleVersion) throw e
            }
        }
        return change()
    }

    private suspend fun newRun(): Long = store.saveRun(RUN, RunStatus.Running, state("created"), RunSnapshot.NO_VERSION)

    /**
     * A started step's [StepRecord.Started.startedAt] is null, for a store that does not record it, or [at], the
     * clock's instant when the step was started; returns the record without it, for comparing the other fields.
     */
    private fun StepRecord?.startTimeChecked(at: Instant = clock.instant()): StepRecord? {
        if (this !is StepRecord.Started || startedAt == null) return this
        assertEquals(at, startedAt, "startedAt of $step must be the store clock's instant when it was started")
        return withStartedAt(null)
    }

    private fun inTenMinutes(): Instant = clock.instant().plus(Duration.ofMinutes(10))

    private suspend fun <T> race(action: suspend (writer: Int, store: ExecutionStore) -> T): List<Pair<Int, Result<T>>> {
        val stores = listOf(store, second)
        return withContext(Dispatchers.Default) {
            val start = CompletableDeferred<Unit>()
            val writers = (0 until WRITERS).map { writer ->
                async {
                    start.await()
                    val outcome = try {
                        Result.success(action(writer, stores[writer % stores.size]))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        Result.failure(e)
                    }
                    writer to outcome
                }
            }
            start.complete(Unit)
            writers.awaitAll()
        }
    }

    private fun conflictIn(outcome: Result<*>): ExecutionConflictException {
        val failure = outcome.exceptionOrNull()
        if (failure !is ExecutionConflictException) {
            return fail("Expected ExecutionConflictException (KAIT-E126), got $failure", failure)
        }
        assertConflictShape(failure)
        return failure
    }

    /** The code of the configuration error [call] refuses with; null when it returns. */
    private suspend fun codeOf(call: suspend () -> Any?): String? = try {
        call()
        null
    } catch (refused: KaitConfigurationException) {
        refused.code
    }

    private suspend fun conflictOf(block: suspend () -> Unit): ExecutionConflictException {
        try {
            block()
        } catch (conflict: ExecutionConflictException) {
            assertConflictShape(conflict)
            return conflict
        }
        return fail("Expected ExecutionConflictException (KAIT-E126), but the change was applied.")
    }

    private fun assertConflictShape(conflict: ExecutionConflictException) {
        assertEquals("KAIT-E126", conflict.code)
        val message = conflict.message!!
        assertTrue(message.startsWith("KAIT-E126: ") && !message.startsWith("KAIT-E126: KAIT-E126"), message)
    }

    private suspend fun rejects(block: suspend () -> Unit) {
        try {
            block()
        } catch (expected: IllegalArgumentException) {
            return
        }
        fail<Unit>("Expected IllegalArgumentException, but the call was accepted.")
    }

    private companion object {
        const val RUN = "run-1"
        const val WRITERS = 8
        const val CONTENDED = 20
        const val NOTE = "ticket 4711, checked with the customer"
        const val WHY = "the wrong customer was billed"

        /** Numbers a store changes when it keeps JSON in a column type that reads them as numbers. */
        const val NUMBERS =
            """{"price":19.90,"limit":1E+2,"offset":-0,"rate":0.10,"id":9007199254740993,"account":123456789012345678901234567890}"""
        val numbers = Json.parseToJsonElement(NUMBERS)
        val book = StepKey("book", 1)
        val search = StepKey("search", 1)
        val intent = json("hotel" to "hotel-1", "price" to "240 USD")
        val changed = json("hotel" to "hotel-2", "price" to 240)
        val result = json("booking" to "B-1")
        val error = json("error" to "sold out")
        val binding = ApprovalBinding(
            runId = RUN,
            step = book,
            toolName = "create_booking",
            argumentsHash = canonicalArgumentsHash(buildJsonObject { put("hotel", "hotel-1"); put("price", 240) }),
            principal = "alice",
            tenant = "acme",
            domainVersion = "quote-7@3",
        )

        fun state(label: String): JsonElement = buildJsonObject { put("label", label) }

        fun json(vararg pairs: Pair<String, Any>): JsonObject = buildJsonObject {
            pairs.forEach { (key, value) ->
                when (value) {
                    is Number -> put(key, value)
                    else -> put(key, value.toString())
                }
            }
        }
    }
}
