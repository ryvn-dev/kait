package dev.ryvn.kait.records

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * What every [RunRecords] store of this repository records and reads: the store's own events in the same write as the
 * change they describe, appended events in one committed order, duplicates, sealing and the summary. Each store's test
 * extends it with a store over new storage, a second store over the same storage as another worker would open, the
 * lease seams the stale-grant case needs, and a way to fill a record.
 */
@OptIn(ExperimentalKaitApi::class)
abstract class RunRecordsContract {
    /** A store over new, empty storage; it is also a [RunLeases] store. */
    protected abstract fun recordStore(): RunRecords

    /** Another store over the storage of the last [recordStore], as a second worker or a restarted process opens it. */
    protected abstract fun secondStore(): RunRecords

    /** Ends the lease of [runId] on the store's side, as if its worker had been paused past its end. */
    protected abstract fun expireLease(runId: String)

    /** The nonce of the live lease of [runId], or null. */
    protected abstract fun leaseNonce(runId: String): String?

    /** Records events of [runId] until [room] more fit under the 100,000 a record takes, and changes nothing else of it. */
    protected abstract suspend fun fillRecord(runId: String, room: Int)

    protected open fun dispose() {}

    @AfterEach
    fun disposeStores() = dispose()

    private val state = JsonObject(emptyMap())

    protected fun runEvent(kind: String, data: JsonObject, refs: JsonObject = JsonObject(emptyMap())): JsonObject = buildJsonObject {
        put("v", 1)
        put("kind", kind)
        put("data", data)
        put("refs", refs)
    }

    private fun modelStarted(call: String) = runEvent("model.started", buildJsonObject { put("call", call); put("step", 0) })

    protected fun kinds(record: JsonObject): List<String> = events(record).map { it["kind"]!!.jsonPrimitive.content }

    protected fun events(record: JsonObject): List<JsonObject> = record["events"]!!.jsonArray.map { it.jsonObject }

    protected fun summary(record: JsonObject): Triple<String, String, List<String>> {
        val summary = record["summary"]!!.jsonObject
        return Triple(
            summary["status"]!!.jsonPrimitive.content,
            summary["next"]!!.jsonPrimitive.content,
            summary["uncertain"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }

    /** [record] without the time it was read at, the one thing that two reads of an unchanged run differ in. */
    protected fun withoutTimeOfRead(record: JsonObject): JsonObject =
        JsonObject(record + ("read" to JsonObject(record.getValue("read").jsonObject - "atMs")))

    /** Which of the facts in the record's `read` hold. */
    private fun readFacts(record: JsonObject): Set<String> =
        record["read"]?.jsonObject.orEmpty().filter { (_, value) -> value == JsonPrimitive(true) }.keys

    protected suspend fun conflict(block: suspend () -> Unit): ExecutionConflictException {
        try {
            block()
        } catch (e: ExecutionConflictException) {
            return e
        }
        fail<Unit>("expected KAIT-E126")
        error("unreachable")
    }

    protected suspend fun unreadable(block: suspend () -> Unit): KaitConfigurationException {
        try {
            block()
        } catch (e: KaitConfigurationException) {
            assertEquals("KAIT-E228", e.code)
            return e
        }
        fail<Unit>("expected KAIT-E228")
        error("unreachable")
    }

    private fun binding(runId: String, step: StepKey, tool: String = "create_booking", principal: String = "alice") =
        ApprovalBinding(runId, step, tool, "hash", principal, "acme", "quote@1")

    @Test
    fun `a new run's record opens with the creation at sequence zero, summary first`() = runBlocking {
        val store = recordStore()
        val version = store.saveRun("open", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val record = store.runRecord("open")
        assertEquals(listOf("summary", "read", "format", "table", "recordId", "coverage", "through", "events"), record.keys.toList())
        assertEquals(listOf("status", "lastCode", "next", "uncertain"), record["summary"]!!.jsonObject.keys.toList())
        assertEquals(
            listOf("atMs", "leaseLive", "stepLeaseLive", "awaitingDecision", "approvalExpired", "runFinished"),
            record["read"]!!.jsonObject.keys.toList(),
        )
        assertEquals(2L, record["format"]!!.jsonPrimitive.long)
        assertEquals(2L, record["table"]!!.jsonPrimitive.long)
        UUID.fromString(record["recordId"]!!.jsonPrimitive.content)
        assertEquals("fromCreation", record["coverage"]!!.jsonPrimitive.content)
        assertEquals(0L, record["through"]!!.jsonPrimitive.long)
        val created = events(record).single()
        assertEquals(listOf("seq", "atMs", "kind", "version", "status"), created.keys.toList())
        assertEquals(0L, created["seq"]!!.jsonPrimitive.long)
        assertEquals(version, created["version"]!!.jsonPrimitive.long)
        assertEquals(Triple("incomplete", "resume", emptyList<String>()), summary(record))
        assertEquals(JsonNull, record["summary"]!!.jsonObject["lastCode"])
        assertEquals(withoutTimeOfRead(record), withoutTimeOfRead(store.runRecord("open")), "reading the record changed it")
    }

    @Test
    fun `each change the store makes records its event in the same write, and a refused change records none`() = runBlocking {
        val store = recordStore()
        var v = store.saveRun("facts", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val versions = mutableListOf(v)
        v = store.saveRun("facts", RunStatus.Running, state, v).also(versions::add)
        v = store.saveRun("facts", RunStatus.Waiting, state, v).also(versions::add)
        v = store.saveRun("facts", RunStatus.Running, state, v).also(versions::add)
        val charge = StepKey("charge", 1)
        v = store.startStep("facts", charge, state, v).also(versions::add)
        v = store.completeStep("facts", charge, state, v).also(versions::add)
        assertEquals(v, store.completeStep("facts", charge, state, v), "an identical completion returns its version")
        val refund = StepKey("refund", 1)
        v = store.startStep("facts", refund, state, v).also(versions::add)
        v = store.failStep("facts", refund, state, v).also(versions::add)
        conflict { store.saveRun("facts", RunStatus.Running, state, v - 1) }
        conflict { store.startStep("facts", charge, state, v) }
        val book = StepKey("book", 1)
        v = store.requestApproval("facts", "approval-1", binding("facts", book), Instant.now().plusSeconds(600), v).also(versions::add)
        store.decideApproval("facts", "approval-1", approved = true, decidedBy = "manager")
        v = store.startStep("facts", book, buildJsonObject { put("approvalId", "approval-1") }, v).also(versions::add)
        v = store.completeStep("facts", book, state, v).also(versions::add)
        v = store.requestApproval("facts", "approval-2", binding("facts", StepKey("cancel", 1)), Instant.now().plusSeconds(600), v)
            .also(versions::add)
        store.decideApproval("facts", "approval-2", approved = false, decidedBy = "manager")
        v = store.saveRun("facts", RunStatus.Finished, state, v).also(versions::add)

        val record = store.runRecord("facts")
        assertEquals(
            listOf(
                "run.created", "run.checkpoint", "run.paused", "run.resumed", "step.started", "step.completed", "step.started",
                "step.failed", "approval.requested", "approval.approved", "step.started", "approval.used", "step.completed",
                "approval.requested", "approval.denied", "run.finished",
            ),
            kinds(record),
        )
        val shown = events(record)
        assertEquals((0L until shown.size).toList(), shown.map { it["seq"]!!.jsonPrimitive.long })
        assertEquals(listOf("o1", "o1", "o2", "o2", "o3", "o3", "o3", "o3", "o3", "o4", "o4"), shown.mapNotNull { it["op"]?.jsonPrimitive?.content })
        assertEquals(listOf("a1", "a1", "a1", "a2", "a2"), shown.mapNotNull { it["approval"]?.jsonPrimitive?.content })
        val changed = shown.filter { it["kind"]!!.jsonPrimitive.content !in setOf("approval.approved", "approval.denied", "approval.used") }
        assertEquals(versions, changed.map { it["version"]!!.jsonPrimitive.long })
        assertEquals(Triple("finished", "done", emptyList<String>()), summary(record))
    }

    @Test
    fun `an appended event takes the next sequence and never moves the run version`() = runBlocking {
        val store = recordStore()
        val v = store.saveRun("observe", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val call = UUID.randomUUID().toString()
        store.appendRunEvent("observe", UUID.randomUUID().toString(), modelStarted(call))
        store.appendRunEvent(
            "observe", UUID.randomUUID().toString(),
            runEvent("attempt.started", buildJsonObject { put("call", call); put("attempt", 1); put("target", "model") }),
        )
        val record = store.runRecord("observe")
        assertEquals(listOf("run.created", "model.started", "attempt.started"), kinds(record))
        assertEquals(2L, record["through"]!!.jsonPrimitive.long)
        assertEquals(call, events(record)[1]["call"]!!.jsonPrimitive.content)
        assertEquals(v, store.loadRun("observe")!!.run.version)
        val next = store.saveRun("observe", RunStatus.Running, state, v)
        assertEquals(next, events(store.runRecord("observe")).last()["version"]!!.jsonPrimitive.long)
    }

    @Test
    fun `duplicates - the same event id again records nothing, other content is refused, and a stale grant cannot append`() = runBlocking {
        val store = recordStore()
        val leases = store as RunLeases
        val id = UUID.randomUUID().toString()
        val first = modelStarted(UUID.randomUUID().toString())
        val inside = CompletableDeferred<Unit>()
        val takenOver = CompletableDeferred<Unit>()
        val stale = async(Dispatchers.Default) {
            leases.withRunLease("dup") {
                store.saveRun("dup", RunStatus.Running, state, RunSnapshot.NO_VERSION)
                store.appendRunEvent("dup", id, first)
                store.appendRunEvent("dup", id, first)
                unreadable { store.appendRunEvent("dup", id, modelStarted(UUID.randomUUID().toString())) }
                inside.complete(Unit)
                takenOver.await()
                conflict { store.appendRunEvent("dup", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString())) }
            }
        }
        inside.await()
        val before = store.runRecord("dup")
        expireLease("dup")
        val successor = secondStore()
        (successor as RunLeases).withRunLease("dup") { }
        takenOver.complete(Unit)
        assertEquals(ExecutionConflictReason.StaleVersion, stale.await().reason)
        val after = store.runRecord("dup")
        assertEquals(listOf("run.created", "model.started"), kinds(before))
        assertEquals(kinds(before) + listOf("lease.lost", "lease.acquired", "lease.released"), kinds(after))
        assertEquals(listOf(1L, 1L, 2L, 2L), events(after).mapNotNull { it["epoch"]?.jsonPrimitive?.long })
        assertEquals(events(before), events(after).take(2))
        assertEquals(ExecutionConflictReason.StaleVersion, conflict { store.appendRunEvent("dup", id, first) }.reason)
    }

    @Test
    fun `sealed - a finished run's record ends with run finished and refuses a fresh event`() = runBlocking {
        val store = recordStore()
        val v = store.saveRun("sealed", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val call = UUID.randomUUID().toString()
        val id = UUID.randomUUID().toString()
        store.appendRunEvent("sealed", id, modelStarted(call))
        store.saveRun("sealed", RunStatus.Finished, state, v)
        val refused = conflict { store.appendRunEvent("sealed", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString())) }
        assertEquals(ExecutionConflictReason.RunFinished, refused.reason)
        store.appendRunEvent("sealed", id, modelStarted(call))
        val record = secondStore().runRecord("sealed")
        assertEquals(listOf("run.created", "model.started", "run.finished"), kinds(record))
        assertEquals(Triple("finished", "done", emptyList<String>()), summary(record))
    }

    @Test
    fun `full - a full record still takes a lease, the end of each started step and the finish, and refuses every start`() = runBlocking {
        val store = recordStore()
        val leases = store as RunLeases
        val intent = buildJsonObject { put("tool", "charge") }
        val steps = listOf("completed", "failed", "reconciledDone", "reconciledFailed", "last").map { StepKey(it, 1) }
        var v = RunSnapshot.NO_VERSION
        leases.withRunLease("full") {
            v = store.saveRun("full", RunStatus.Running, state, v)
            for (step in steps.dropLast(1)) v = store.startStep("full", step, intent, v)
            v = store.requestApproval("full", "approval-1", binding("full", StepKey("book", 1)), Instant.now().plusSeconds(600), v)
            fillRecord("full", room = 1)
            v = store.startStep("full", steps.last(), intent, v)
        }
        val full = events(store.runRecord("full"))
        assertEquals(100_000, full.size)

        leases.withRunLease("full") {
            val refused = mapOf<String, suspend () -> Unit>(
                "start" to { store.startStep("full", StepKey("late", 1), intent, v) },
                "checkpoint" to { store.saveRun("full", RunStatus.Running, state, v) },
                "pause" to { store.saveRun("full", RunStatus.Waiting, state, v) },
                "approval" to { store.requestApproval("full", "approval-2", binding("full", StepKey("ship", 1)), Instant.now().plusSeconds(600), v) },
                "decision" to { store.decideApproval("full", "approval-1", approved = true, decidedBy = "manager") },
                "event" to { store.appendRunEvent("full", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString())) },
                "end without a start" to { store.failStep("full", StepKey("never", 1), state, v) },
            )
            for ((change, attempt) in refused) {
                val error = runCatching { attempt() }.exceptionOrNull()
                assertTrue(error is IllegalStateException && "new run id" in error.message!!, "$change: $error")
            }
            assertEquals(v, store.loadRun("full")!!.run.version)
            assertEquals(steps.toSet(), store.loadRun("full")!!.outcomeUnknown.map { it.step }.toSet())

            v = store.completeStep("full", steps[0], state, v)
            v = store.failStep("full", steps[1], state, v)
            store.reconcileCompleted("full", steps[2], "charged")
            store.reconcileFailed("full", steps[3], "the charge never arrived")
            expireLease("full")
        }
        leases.withRunLease("full") {
            v = store.completeStep("full", steps[4], state, store.loadRun("full")!!.run.version)
            store.saveRun("full", RunStatus.Finished, state, v)
        }

        val record = secondStore().runRecord("full")
        assertEquals(full, events(record).take(full.size))
        val ends = listOf("step.completed", "step.failed", "step.completed", "step.failed", "step.completed", "run.finished")
        assertEquals(ends, kinds(record).drop(full.size))
        assertEquals(Triple("finished", "done", emptyList<String>()), summary(record))
    }

    @Test
    fun `a run the store does not have is not found, for reading and for appending`() = runBlocking {
        val store = recordStore()
        assertEquals(ExecutionConflictReason.RunNotFound, conflict { store.runRecord("absent") }.reason)
        val append = conflict { store.appendRunEvent("absent", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString())) }
        assertEquals(ExecutionConflictReason.RunNotFound, append.reason)
    }

    @Test
    fun `an event the format does not have is refused before anything is recorded`() = runBlocking {
        val store = recordStore()
        store.saveRun("refuse", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val before = store.runRecord("refuse")
        unreadable { store.appendRunEvent("refuse", "not-a-uuid", modelStarted(UUID.randomUUID().toString())) }
        unreadable { store.appendRunEvent("refuse", UUID.randomUUID().toString(), runEvent("run.finished", buildJsonObject { put("version", 9) })) }
        unreadable { store.appendRunEvent("refuse", UUID.randomUUID().toString(), runEvent("model.said", JsonObject(emptyMap()))) }
        assertEquals(withoutTimeOfRead(before), withoutTimeOfRead(store.runRecord("refuse")))
    }

    @Test
    fun `parallel - two writers and a reader see one committed order with no gap`() = runBlocking {
        val store = recordStore()
        store.saveRun("race", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        val reads = mutableListOf<List<JsonObject>>()
        coroutineScope {
            val writers = (1..2).map {
                async(Dispatchers.IO) {
                    repeat(25) { store.appendRunEvent("race", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString())) }
                }
            }
            val reader = launch(Dispatchers.IO) {
                repeat(20) { reads += events(secondStore().runRecord("race")) }
            }
            writers.awaitAll()
            reader.join()
        }
        val all = events(store.runRecord("race"))
        assertEquals((0L..50L).toList(), all.map { it["seq"]!!.jsonPrimitive.long })
        assertEquals(50, all.map { it["call"] }.filterNotNull().toSet().size)
        reads.forEach { read -> assertEquals(all.take(read.size), read, "a reader saw something other than a committed prefix") }
    }

    @Test
    fun `a started step with no live lease reads reconcile, and wait while its lease is live`() = runBlocking {
        val store = recordStore()
        val leases = store as RunLeases
        var v = store.saveRun("crash", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        v = store.startStep("crash", StepKey("charge", 1), state, v)
        assertEquals(Triple("incomplete", "reconcile", listOf("o1")), summary(store.runRecord("crash")))
        store.completeStep("crash", StepKey("charge", 1), state, v)
        assertEquals(Triple("incomplete", "resume", emptyList<String>()), summary(store.runRecord("crash")))

        val running = leases.withRunLease("live") {
            val created = store.saveRun("live", RunStatus.Running, state, RunSnapshot.NO_VERSION)
            store.startStep("live", StepKey("charge", 1), state, created)
            summary(secondStore().runRecord("live"))
        }
        assertEquals(Triple("running", "wait", listOf("o1")), running)
        assertEquals(Triple("incomplete", "reconcile", listOf("o1")), summary(store.runRecord("live")))
    }

    @Test
    fun `a waiting run with a pending approval reads decide`() = runBlocking {
        val store = recordStore()
        var v = store.saveRun("decide", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        v = store.requestApproval("decide", "approval-1", binding("decide", StepKey("book", 1)), Instant.now().plusSeconds(600), v)
        v = store.saveRun("decide", RunStatus.Waiting, state, v)
        store.appendRunEvent("decide", UUID.randomUUID().toString(), runEvent("run.returned", buildJsonObject { put("version", v) }))
        assertEquals(Triple("paused", "decide", emptyList<String>()), summary(store.runRecord("decide")))
        store.decideApproval("decide", "approval-1", approved = true, decidedBy = "manager")
        assertEquals(Triple("paused", "resume", emptyList<String>()), summary(store.runRecord("decide")))
    }

    @Test
    fun `a record names the status its run began with, and at its finish the steps left open and who finished it`() = runBlocking {
        val store = recordStore()
        fun turn(phase: String, by: String? = null) = buildJsonObject {
            put("kaitTurn", 6)
            put("phase", phase)
            by?.let { put("by", it) }
        }
        val finishes = listOf(
            state to "scope", JsonNull to "scope", turn("finished") to "turn", turn("abandoned", "finishRun") to "finishRun",
            turn("abandoned", "expiry") to "expiry", turn("abandoned") to null,
        )
        finishes.forEachIndexed { index, (finish, by) ->
            val runId = "finish-$index"
            val status = if (index % 2 == 0) RunStatus.Running else RunStatus.Waiting
            var v = store.saveRun(runId, status, state, RunSnapshot.NO_VERSION)
            repeat(index) { v = store.startStep(runId, StepKey("charge", it + 1), state, v) }
            if (index > 0) v = store.completeStep(runId, StepKey("charge", 1), state, v)
            store.saveRun(runId, RunStatus.Finished, finish, v)

            val shown = events(store.runRecord(runId))

            assertEquals(status.name, shown.first()["status"]?.text(), runId)
            assertEquals("run.finished", shown.last()["kind"]!!.text())
            assertEquals((index - 1).coerceAtLeast(0).toLong(), shown.last()["openSteps"]?.jsonPrimitive?.long, runId)
            assertEquals(by, shown.last()["by"]?.text(), runId)
        }
    }

    @Test
    fun `a step's start names the call of its intent, and its end says whether the lease that started it ended it`() = runBlocking {
        val store = recordStore()
        val leases = store as RunLeases
        val call = UUID.randomUUID().toString()
        val (own, left) = StepKey("own", 1) to StepKey("left", 1)
        var v = RunSnapshot.NO_VERSION
        leases.withRunLease("ends") {
            v = store.saveRun("ends", RunStatus.Running, state, v)
            v = store.startStep("ends", own, buildJsonObject { put("tool", "charge"); put("call", call) }, v)
            v = store.completeStep("ends", own, state, v)
            v = store.startStep("ends", left, buildJsonObject { put("call", "not a call's id") }, v)
        }
        leases.withRunLease("ends") {
            v = store.failStep("ends", left, state, v)
            v = store.failStep("ends", StepKey("never", 1), state, v)
        }
        v = store.saveRun("unleased", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        v = store.startStep("unleased", own, state, v)
        store.completeStep("unleased", own, state, v)

        fun steps(runId: String, field: String) = runBlocking { events(store.runRecord(runId)) }
            .filter { it["kind"]!!.text().startsWith("step.") }.map { it["kind"]!!.text() to it[field]?.text() }
        assertEquals(
            listOf("step.started" to call, "step.completed" to null, "step.started" to null, "step.failed" to null, "step.failed" to null),
            steps("ends", "call"),
        )
        assertEquals(
            listOf(
                "step.started" to null, "step.completed" to "owner", "step.started" to null, "step.failed" to "other", "step.failed" to null,
            ),
            steps("ends", "by"),
        )
        assertEquals(listOf("step.started" to null, "step.completed" to null), steps("unleased", "by"))
    }

    @Test
    fun `an approval that expired unused is recorded with the refusal of its call, and only there`() = runBlocking {
        val store = recordStore()
        val book = StepKey("book", 1)
        for (approved in listOf(false, true)) {
            val runId = "late-$approved"
            var v = store.saveRun(runId, RunStatus.Running, state, RunSnapshot.NO_VERSION)
            v = store.requestApproval(runId, "approval-1", binding(runId, book), store.now().plusMillis(400), v)
            v = store.requestApproval(runId, "approval-2", binding(runId, StepKey("ship", 1)), store.now().plusSeconds(600), v)
            if (approved) store.decideApproval(runId, "approval-1", approved = true, decidedBy = "manager")
            v = store.saveRun(runId, RunStatus.Waiting, state, v)
            assertEquals(setOf("awaitingDecision"), readFacts(store.runRecord(runId)))
            while (store.now().isBefore(store.loadApproval(runId, "approval-1")!!.expiresAt)) delay(20)
            val undecided = if (approved) emptySet() else setOf("approvalExpired")
            assertEquals(setOf("awaitingDecision") + undecided, readFacts(store.runRecord(runId)))

            v = store.failStep(runId, StepKey("ship", 1), state, v)
            store.failStep(runId, book, state, v)

            val record = store.runRecord(runId)
            assertEquals(listOf("step.failed", "step.failed", "approval.expired"), kinds(record).takeLast(3), "approved: $approved")
            assertEquals("a1", events(record).last()["approval"]!!.text())
            assertEquals(setOf("awaitingDecision"), readFacts(record))
            val late = conflict { store.decideApproval(runId, "approval-1", approved = true, decidedBy = "manager") }
            assertEquals(if (approved) ExecutionConflictReason.ApprovalDecided else ExecutionConflictReason.ApprovalExpired, late.reason)
            assertEquals(kinds(record), kinds(store.runRecord(runId)))
            assertEquals(if (approved) "manager" else null, store.loadApproval(runId, "approval-1")!!.decidedBy)
        }
    }

    @Test
    fun `privacy - the store's events hold no id, name, payload, principal or lease nonce`() = runBlocking {
        val store = recordStore()
        val leases = store as RunLeases
        val canary = "canary${UUID.randomUUID().toString().take(8)}"
        val runId = "run-$canary"
        val step = StepKey("step-$canary", 1)
        val payload = buildJsonObject { put("secret", "payload-$canary") }
        var nonce: String? = null
        leases.withRunLease(runId) {
            var v = store.saveRun(runId, RunStatus.Running, payload, RunSnapshot.NO_VERSION)
            nonce = leaseNonce(runId)
            v = store.requestApproval(
                runId, "approval-$canary", ApprovalBinding(runId, step, "tool-$canary", "hash-$canary", "user-$canary", "tenant-$canary", "v-$canary"),
                Instant.now().plusSeconds(600), v,
            )
            store.decideApproval(runId, "approval-$canary", approved = true, decidedBy = "approver-$canary")
            v = store.startStep(runId, step, buildJsonObject { put("approvalId", "approval-$canary"); put("note", "intent-$canary") }, v)
            v = store.completeStep(runId, step, payload, v)
            store.saveRun(runId, RunStatus.Waiting, payload, v)
        }
        val exported = store.runRecord(runId).toString()
        assertNotNull(nonce)
        assertFalse(canary in exported, exported)
        assertFalse(nonce!! in exported, "the record names the lease nonce")
        assertTrue("\"approval.used\"" in exported, exported)
    }

    @Test
    fun `the configurations of a run are the documents it used, in order, an unchanged one once`() = runBlocking {
        val store = recordStore()
        store.saveRun("trip", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        assertEquals(emptyList<JsonObject?>(), store.runConfigurations("trip"))
        for (name in listOf("a", "a", "b", "a")) {
            store.use("trip", configuration(name))
            store.appendRunEvent("trip", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString()))
        }
        assertEquals(listOf("a", "b", "a").map(::configuration), store.runConfigurations("trip"))
        assertEquals(listOf("a", "b", "a").map(::configuration), secondStore().runConfigurations("trip"))
        assertEquals(4, kinds(store.runRecord("trip")).count { it == "config.used" }, "each start or resume names its own")
        assertFalse("cancel_booking" in store.runRecord("trip").toString(), "the record shows the document")
        assertEquals(ExecutionConflictReason.RunNotFound, conflict { store.runConfigurations("other") }.reason)
    }

    @Test
    fun `work before the first configuration was under one that is not recorded`() = runBlocking {
        val store = recordStore()
        store.saveRun("older", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.appendRunEvent("older", UUID.randomUUID().toString(), modelStarted(UUID.randomUUID().toString()))
        assertEquals(listOf<JsonObject?>(null), store.runConfigurations("older"))
        store.use("older", configuration("a"))
        assertEquals(listOf(null, configuration("a")), store.runConfigurations("older"))

        val v = store.saveRun("steps", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.startStep("steps", StepKey("charge", 1), state, v)
        assertEquals(listOf<JsonObject?>(null), store.runConfigurations("steps"), "a step stored without an agent")

        val asked = store.saveRun("asked", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.requestApproval("asked", "approval-1", binding("asked", StepKey("book", 1)), Instant.now().plusSeconds(600), asked)
        assertEquals(listOf<JsonObject?>(null), store.runConfigurations("asked"), "a person was asked")
    }

    @Test
    fun `work of an earlier version after a configuration was named is under one that is not recorded`() = runBlocking {
        val store = recordStore()
        store.saveRun("back", RunStatus.Running, state, RunSnapshot.NO_VERSION)
        store.use("back", configuration("a"))
        val call = UUID.randomUUID().toString()
        fun attempt(vararg more: Pair<String, String>) = runEvent(
            "attempt.started",
            buildJsonObject { put("call", call); put("attempt", 1); put("target", "model"); more.forEach { (key, value) -> put(key, value) } },
        )
        store.appendRunEvent("back", UUID.randomUUID().toString(), modelStarted(call))
        store.appendRunEvent("back", UUID.randomUUID().toString(), attempt("attemptId" to UUID.randomUUID().toString()))
        assertEquals(listOf<JsonObject?>(configuration("a")), store.runConfigurations("back"))
        store.appendRunEvent("back", UUID.randomUUID().toString(), attempt())
        assertEquals(listOf(configuration("a"), null), store.runConfigurations("back"))
    }

    /** What an agent with one tool of [description] could have as its manifest. */
    protected fun configuration(description: String): JsonObject = buildJsonObject {
        put("schemaVersion", 2)
        put("tools", JsonArray(listOf(buildJsonObject { put("name", "cancel_booking"); put("description", description) })))
    }

    /** Records that run [runId] uses [document] from here on, as the runtime does. */
    protected suspend fun RunRecords.use(runId: String, document: JsonObject, eventId: String = UUID.randomUUID().toString()) = appendRunEvent(
        runId, eventId,
        runEvent(
            "config.used",
            buildJsonObject { put("config", configOf(document)) },
            buildJsonObject { put("config", document) },
        ),
    )

    protected fun configOf(document: JsonObject): String = canonicalArgumentsHash(document).removePrefix("sha256:")

    protected fun JsonElement.text(): String = jsonPrimitive.content

    protected fun JsonObject.array(key: String): JsonArray = this[key]!!.jsonArray

    protected fun JsonObject.number(key: String): Long = (this[key] as JsonPrimitive).long
}
