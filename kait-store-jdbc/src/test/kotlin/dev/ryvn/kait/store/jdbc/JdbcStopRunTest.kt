@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StopRequest
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.runStop
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** A stop asked over one store of a turn that runs over another one, both on one database, as two processes have them. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcStopRunTest {

    /** A new store over the tables of this test, as a separate process would open it. */
    protected abstract fun store(): JdbcExecutionStore

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        store().createSchema()
    }

    @AfterEach
    fun dropTables() = disposeStorage()

    @Serializable
    private data class Parcel(val item: String)

    private val shipped = CopyOnWriteArrayList<String>()
    private val asked = AtomicInteger()

    private fun ship(vararg items: String) =
        items.map { ToolCall("call-$it", "ship", buildJsonObject { put("item", it) }) }

    private fun reply(calls: List<ToolCall>, text: String) = ModelResponse(
        Message.Assistant(if (calls.isEmpty()) text else "", calls), Usage(1, 1),
        if (calls.isEmpty()) FinishReason.Stop else FinishReason.ToolCalls,
    )

    /** An agent that ships four items in two steps of its model; a person has to agree to those in [asks]. */
    private fun shipper(store: ExecutionStore, run: String, asks: Set<String> = emptySet()): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            asked.incrementAndGet()
            when (request.messages.count { it is Message.ToolOutput }) {
                0 -> reply(ship("a", "b"), "")
                2 -> reply(ship("c", "d"), "")
                else -> reply(emptyList(), "shipped all")
            }
        }
        maxRetries = 0
        executionStore = store
        tools {
            writeTool<Parcel>(
                "ship", "Ship an item",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { parcel, _ -> "$run:${parcel.item}" },
                approval = if (asks.isEmpty()) null else requireApproval(
                    principal = { _, _ -> "shop" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true }, expiresIn = 1.hours, onlyWhen = { parcel, _ -> parcel.item in asks },
                ),
            ) { parcel, _, key -> "shipped ${parcel.item}".also { shipped += key } }
        }
    }

    /** An agent that hands everything to [shipper]. */
    private fun dispatcher(store: ExecutionStore, run: String): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            asked.incrementAndGet()
            val told = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (told != null) reply(emptyList(), told.text)
            else reply(listOf(ToolCall("d1", "ship_all", buildJsonObject { put("message", "ship them") })), "")
        }
        maxRetries = 0
        executionStore = store
        childAgent("ship_all", shipper(store, run), "Ships everything") { _, _ -> ToolDecision.Allow }
    }

    /** [store] as a worker uses it; [before] runs before each change it asks for. */
    private class Watched(
        private val store: JdbcExecutionStore,
        private val before: suspend (number: Int) -> Unit,
    ) : RunStops, RunLeases by store, RunRecords {
        private val changes = AtomicInteger()

        private suspend fun <T> change(block: suspend () -> T): T {
            before(changes.incrementAndGet())
            return block()
        }

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long =
            change { store.saveRun(runId, status, state, expectedVersion) }

        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            change { store.startStep(runId, step, intent, expectedVersion) }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
            change { store.completeStep(runId, step, result, expectedVersion) }

        override suspend fun requestStop(runId: String, by: String, reason: String?, resumable: Boolean): StopRequest =
            store.requestStop(runId, by, reason, resumable)

        override suspend fun stopRequest(runId: String): StopRequest? = store.stopRequest(runId)

        override suspend fun runRecord(runId: String): JsonObject = store.runRecord(runId)

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) =
            store.appendRunEvent(runId, eventId, event)
    }

    private suspend fun kinds(runId: String): List<String> =
        store().runRecord(runId).getValue("events").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }

    /** What the worker of [runId] began after the last request to stop it, by the order in which the store committed both. */
    private suspend fun startedAfterTheStop(runId: String): List<String> =
        kinds(runId).let { it.drop(it.lastIndexOf("run.stopRequested") + 1) }.filter { it == "step.started" }

    /** Asks [runId] to stop, as someone does who may come too late. */
    private suspend fun stopUnlessFinished(runId: String, resumable: Boolean) {
        try {
            store().stopRun(runId, by = "ada", resumable = resumable)
        } catch (e: ExecutionConflictException) {
            assertEquals(ExecutionConflictReason.RunFinished, e.reason)
        }
    }

    private suspend fun childOf(runId: String): String? =
        store().runRecord(runId).getValue("events").jsonArray.map { it.jsonObject }
            .firstNotNullOfOrNull { it["childRun"]?.jsonPrimitive?.contentOrNull }

    @Test
    fun `a stop from another process before any stored change starts nothing more, and a resume ships the rest once`(): Unit = runBlocking {
        for (resumable in listOf(false, true)) {
            var at = 2
            while (true) {
                val run = "run-$resumable-$at"
                shipped.clear()
                var before: Pair<Int, Int>? = null
                val worker = Watched(store()) { number ->
                    if (number == at) {
                        store().stopRun(run, by = "ada", reason = "wrong customer", resumable = resumable)
                        before = shipped.size to asked.get()
                    }
                }
                val turn = shipper(worker, run).start("ship", Unit, run, owner = null)
                val (sent, requests) = before ?: break
                assertEquals(sent, shipped.size, "a handler began after the stop before change $at")
                assertTrue(asked.get() - requests <= 1, "the model was asked again after the stop before change $at")
                val stop = assertNotNull(store().runStop(run))
                assertTrue(stop.stopped)
                assertEquals(shipped.toList(), stop.completedWrites.map { it.idempotencyKey })
                assertEquals(emptyList(), stop.unknownWrites)
                assertEquals(emptyList(), startedAfterTheStop(run))
                if (turn !is Turn.Completed) {
                    assertEquals(stop.request, assertIs<Turn.Stopped>(turn).request)
                    assertEquals(if (resumable) RunStatus.Waiting else RunStatus.Finished, store().loadRun(run)!!.run.status)
                    if (resumable) assertIs<Turn.Completed>(shipper(store(), run).resume(run, Unit, null))
                }
                if (resumable) assertEquals(listOf("a", "b", "c", "d").map { "$run:$it" }, shipped.toList())
                at++
            }
            assertTrue(at > 12, "only ${at - 2} changes were stopped at")
        }
    }

    @Test
    fun `of a stop and a step's start that two processes send at once, a start committed after the stop never happens`(): Unit = runBlocking {
        var refused = 0
        repeat(ROUNDS) { round ->
            val run = "race-$round"
            val at = 2 + round % 10
            val together = CompletableDeferred<Unit>()
            val worker = Watched(store()) { number -> if (number == at) together.complete(Unit) }

            withContext(Dispatchers.Default) {
                val turn = async { shipper(worker, run).start("ship", Unit, run, owner = null) }
                val stop = async {
                    together.await()
                    stopUnlessFinished(run, resumable = round % 2 == 0)
                }
                stop.await()
                if (turn.await() is Turn.Stopped) refused++
            }

            val stop = store().runStop(run) ?: return@repeat
            assertEquals(emptyList(), startedAfterTheStop(run))
            assertTrue(stop.stopped)
            assertEquals(shipped.filter { it.startsWith("$run:") }, stop.completedWrites.map { it.idempotencyKey })
        }
        assertTrue(refused > 0, "no turn was stopped in $ROUNDS rounds")
    }

    @Test
    fun `of two processes that ask at once one request stays, and a request to finish is in force after both`(): Unit = runBlocking {
        repeat(ROUNDS) { round ->
            val run = "ask-$round"
            store().saveRun(run, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
            val together = CompletableDeferred<Unit>()
            val endings = listOf(true, round % 2 == 0)

            val answers = withContext(Dispatchers.Default) {
                val asking = endings.mapIndexed { index, resumable ->
                    async {
                        together.await()
                        store().requestStop(run, by = "person-$index", resumable = resumable)
                    }
                }
                together.complete(Unit)
                asking.awaitAll()
            }

            val stored = store().stopRequest(run)!!
            assertTrue(stored in answers)
            assertEquals(endings.all { it }, stored.resumable)
            if (stored.resumable) assertEquals(1, answers.distinct().size)
            assertEquals(if (stored.resumable) 1 else answers.map { it.id }.distinct().size, kinds(run).count { it == "run.stopRequested" })
        }
    }

    @Test
    fun `a stop sent while a child begins in another process reaches one of the two, and nothing starts below it`(): Unit = runBlocking {
        repeat(ROUNDS) { round ->
            val run = "family-$round"
            val at = 2 + round % 8
            val resumable = round % 2 == 0
            val together = CompletableDeferred<Unit>()
            val worker = Watched(store()) { number -> if (number == at) together.complete(Unit) }

            val turn = withContext(Dispatchers.Default) {
                val turn = async { dispatcher(worker, run).start("ship", Unit, run, owner = OWNER) }
                val stop = async {
                    together.await()
                    stopUnlessFinished(run, resumable)
                }
                stop.await()
                turn.await()
            }

            val stop = store().runStop(run) ?: return@repeat
            assertTrue(stop.stopped, "round $round: $stop")
            assertEquals(shipped.filter { it.startsWith("$run:") }, stop.completedWrites.filter { it.runId != run }.map { it.idempotencyKey })
            for (id in listOfNotNull(run, childOf(run))) {
                if (store().stopRequest(id) != null) assertEquals(emptyList(), startedAfterTheStop(id), "round $round, $id")
            }
            if (resumable && turn is Turn.Stopped) {
                assertIs<Turn.Completed>(dispatcher(store(), run).resume(run, Unit, OWNER))
                assertEquals(listOf("a", "b", "c", "d").map { "$run:$it" }, shipped.filter { it.startsWith("$run:") })
            }
        }
    }

    @Test
    fun `a yes from one process before a stop from another never runs, and its note stays readable`(): Unit = runBlocking {
        val agent = shipper(store(), "r1", asks = setOf("b"))
        val waits = assertIs<Turn.AwaitingApproval>(agent.start("ship", Unit, "r1", owner = OWNER)).approvals.single()
        store().decideApproval("r1", waits.approvalId, approved = true, decidedBy = "bob", note = "ticket 4711")

        val stop = store().stopRun("r1", by = "ada", reason = "wrong customer")

        assertTrue(stop.stopped && stop.request.seen)
        assertEquals(RunStatus.Finished, store().loadRun("r1")!!.run.status)
        assertFalse("r1:b" in shipped)
        assertEquals("ticket 4711", store().loadApproval("r1", waits.approvalId)!!.note)
        assertEquals("ada" to "wrong customer", store().runStop("r1")!!.request.let { it.by to it.reason })
        assertFalse(store().runRecord("r1").toString().let { "ticket 4711" in it || "wrong customer" in it || "\"ada\"" in it })
    }

    private companion object {
        const val ROUNDS = 40
        val OWNER = TurnOwner("shop", "acme")
    }
}
