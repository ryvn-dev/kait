@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a record in format 1 with move table 1 reads as. Each is read here a second time as format 2 with table 2, which must
 * say the same of it, and refuse it for the same event.
 */
class RunRecordFormatTest {
    private val call = "11111111-1111-4111-8111-111111111111"
    private val traversal = "22222222-2222-4222-8222-222222222222"

    private fun event(kind: String, vararg fields: Pair<String, Any>): JsonObject = buildJsonObject {
        put("kind", kind)
        fields.forEach { (key, value) ->
            when (value) {
                is String -> put(key, value)
                is Boolean -> put(key, value)
                is Number -> put(key, value.toLong())
                else -> error("unsupported $value")
            }
        }
    }

    private fun record(vararg events: JsonObject, coverage: String = COVERAGE_FROM_CREATION, through: Long = events.size - 1L): JsonObject =
        buildJsonObject {
            put("format", 1)
            put("table", 1)
            put("recordId", UUID.randomUUID().toString())
            put("coverage", coverage)
            put("through", through)
            putJsonArray("events") {
                events.forEachIndexed { index, event ->
                    add(JsonObject(mapOf("seq" to JsonPrimitive(index.toLong()), "atMs" to JsonPrimitive(1_000L + index)) + event))
                }
            }
        }

    private val created = event("run.created", "version" to 1)

    private fun proposed(op: String = "o1", write: Boolean = true) =
        event("tool.proposed", "op" to op, "call" to call, "traversal" to traversal, "step" to 0, "index" to 0, "write" to write)

    private fun moved(from: String, on: String, to: String, op: String = "o1") =
        event("tool.moved", "op" to op, "call" to call, "traversal" to traversal, "from" to from, "event" to on, "to" to to)

    private fun move(transition: OperationTransition) = moved(transition.from.name, transition.event.name, transition.to.name)

    /** The moves from Proposed to [state] along the fewest transitions. */
    private fun pathTo(state: OperationState): List<OperationTransition> {
        val reached = mutableMapOf(OperationState.Proposed to emptyList<OperationTransition>())
        val queue = ArrayDeque(listOf(OperationState.Proposed))
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            for (next in operationTransitions.filter { it.from == at && it.to !in reached }) {
                reached[next.to] = reached.getValue(at) + next
                queue.addLast(next.to)
            }
        }
        return reached.getValue(state)
    }

    private fun asFormat2(record: JsonObject): JsonObject =
        JsonObject(record + mapOf("format" to JsonPrimitive(2), "table" to JsonPrimitive(2)))

    private fun refusal(record: JsonObject): KaitConfigurationException =
        assertFailsWith<KaitConfigurationException> { replayRunRecord("run-1", record) }.also { assertEquals("KAIT-E228", it.code) }

    private fun refused(record: JsonObject): KaitConfigurationException {
        fun place(error: KaitConfigurationException) = Regex("event [0-9]+ ").find(error.message!!)?.value
        return refusal(record).also { assertEquals(place(it), place(refusal(asFormat2(record)))) }
    }

    private fun summary(record: JsonObject, live: RecordLiveness = RecordLiveness(false, false, false)): JsonObject =
        replayRunRecord("run-1", record).summary(live).also { assertEquals(it, replayRunRecord("run-1", asFormat2(record)).summary(live)) }

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    @Test
    fun `the frozen table 2 is the runtime's transition table, starred moves and terminal states included, and has every move of table 1`() {
        val moves = operationTransitions.map { Triple(it.from.name, it.event.name, it.to.name) }.toSet()
        assertEquals(operationTransitions.size, moves.size)
        assertEquals(moves, recordedMoves.getValue(2))
        assertEquals(
            setOf(
                Triple("Executing", "AnsweredWithoutHandler", "Substituted"),
                Triple("AwaitingApproval", "AnsweredWithoutHandler", "Substituted"),
            ),
            recordedMoves.getValue(2) - recordedMoves.getValue(1),
        )
        assertEquals(emptySet(), recordedMoves.getValue(1) - recordedMoves.getValue(2))
        assertEquals(setOf(1L, 2L), recordedMoves.keys)
        assertEquals(OperationState.entries.filter { it.terminal }.map { it.name }.toSet(), recordedTerminalStates)
    }

    @Test
    fun `allEdges - every move of each table replays and every state refuses a move the table does not have`() {
        for (transition in operationTransitions) {
            val path = pathTo(transition.from).map(::move)
            val events = record(created, proposed(), *path.toTypedArray(), move(transition))
            if (Triple(transition.from.name, transition.event.name, transition.to.name) in recordedMoves.getValue(1)) {
                summary(events)
            } else {
                assertTrue("event ${2 + path.size} " in refusal(events).message!!)
                replayRunRecord("run-1", asFormat2(events))
            }
        }
        for (state in OperationState.entries) {
            val path = pathTo(state).map(::move)
            val missing = OperationEvent.entries.first { event -> operationTransitions.none { it.from == state && it.event == event } }
            val bad = 2L + path.size
            val error = refused(record(created, proposed(), *path.toTypedArray(), moved(state.name, missing.name, "Failed")))
            assertTrue("event $bad " in error.message!!, error.message)
        }
    }

    @Test
    fun `mutants - a dropped sequence, a repeated edge, a confirmed call that never ran, a result on another op, a move logged before its compare-and-set`() {
        val gap = record(created, proposed(), moved("Proposed", "GateAllowed", "Authorized")).let { full ->
            val events = (full["events"] as JsonArray).toMutableList()
            events[2] = JsonObject(events[2].jsonObject + ("seq" to JsonPrimitive(3L)))
            JsonObject(full + ("events" to JsonArray(events)))
        }
        assertTrue("event 2 " in refused(gap).message!!)
        val repeated = record(created, proposed(), moved("Proposed", "GateAllowed", "Authorized"), moved("Proposed", "GateAllowed", "Authorized"))
        assertTrue("event 3 " in refused(repeated).message!!)
        val confirmedUnrun = record(created, proposed(), moved("Proposed", "GateAllowed", "Authorized"), moved("Authorized", "EndedCompleted", "Confirmed"))
        assertTrue("event 3 " in refused(confirmedUnrun).message!!)
        val otherOp = record(
            created, proposed(), moved("Proposed", "GateAllowed", "Authorized"),
            moved("Authorized", "HandlerCalled", "Executing", op = "o2"),
        )
        assertTrue("event 3 " in refused(otherOp).message!!)
        val loggedBeforeCas = record(
            created, proposed(), moved("Proposed", "GateAllowed", "Authorized"), moved("Authorized", "HandlerCalled", "Executing"),
            moved("Authorized", "AnsweredWithoutHandler", "Substituted"),
        )
        assertTrue("event 4 " in refused(loggedBeforeCas).message!!)
        val twoStarts = record(created, event("step.started", "op" to "o1", "version" to 2, "write" to true), event("step.started", "op" to "o1", "version" to 3, "write" to true))
        assertTrue("event 2 " in refused(twoStarts).message!!)
        val skippedAttempt = record(
            created, event("model.started", "call" to call, "step" to 0),
            event("attempt.started", "call" to call, "attempt" to 2, "target" to "model"),
        )
        assertTrue("event 2 " in refused(skippedAttempt).message!!)
    }

    @Test
    fun `a record of another format or table, or whose through is not its last sequence, is refused and not renumbered`() {
        val good = record(created)
        assertTrue("format" in refusal(JsonObject(good + ("format" to JsonPrimitive(3)))).message!!)
        assertTrue("table" in refusal(JsonObject(good + ("table" to JsonPrimitive(3)))).message!!)
        assertTrue("through" in refused(record(created, through = 4)).message!!)
        assertTrue("event 1 " in refused(record(created, event("run.created", "version" to 2))).message!!)
        assertTrue("event 2 " in refused(record(created, event("run.finished", "version" to 2), event("run.returned", "version" to 2))).message!!)
    }

    @Test
    fun `an appended event takes only its kind's fields, codes Kait has and source keys in refs, and names no refused value`() {
        val canary = "canary-7f3a"
        fun input(kind: String, data: JsonObject, refs: JsonObject = JsonObject(emptyMap()), id: String = UUID.randomUUID().toString()) =
            runEventInput("run-1", id, buildJsonObject {
                put("v", 1)
                put("kind", kind)
                put("data", data)
                put("refs", refs)
            })
        fun refusedInput(block: () -> Unit) {
            val error = assertFailsWith<KaitConfigurationException> { block() }
            assertEquals("KAIT-E228", error.code)
            assertFalse(canary in error.message!!, error.message)
        }
        refusedInput { input("error.raised", buildJsonObject { put("code", "KAIT-E104"); put("message", canary) }) }
        refusedInput { input("error.raised", buildJsonObject { put("code", canary) }) }
        refusedInput { input("step.started", buildJsonObject { put("version", 1); put("write", true) }, buildJsonObject { put("op", canary) }) }
        refusedInput { input("error.raised", buildJsonObject { put("code", "OTHER") }, id = canary) }
        refusedInput { input("error.raised", buildJsonObject { put("code", "OTHER"); put("op", "o1") }) }
        refusedInput { input("error.raised", buildJsonObject { put("code", "OTHER") }, buildJsonObject { put("tool", canary) }) }
        refusedInput { input("model.started", buildJsonObject { put("call", canary); put("step", 0) }) }
        refusedInput { input("attempt.failed", buildJsonObject { put("call", call); put("attempt", 1); put("target", "model"); put("durationMs", 3); put("code", "KAIT-E301"); put("status", 99) }) }
        refusedInput { input("tool.moved", buildJsonObject { put("call", call); put("traversal", traversal); put("from", "Authorized"); put("event", "EndedCompleted"); put("to", "Confirmed") }, buildJsonObject { put("op", "k") }) }

        val accepted = input(
            "error.raised", buildJsonObject { put("code", "KAIT-E127"); put("call", call) }, buildJsonObject { put("op", "step:secret@1") },
        )
        val stored = storedRunEvent(accepted, mapOf("op" to "o1"))
        assertEquals(listOf("kind", "op", "call", "code"), stored.keys.toList())
        assertFalse("secret" in stored.toString())
    }

    @Test
    fun `the store's facts carry only the version, the write flag and aliases`() {
        val step = StepKey("charge card 4242", 3)
        val fact = stepFact("step.started", step, JsonNull, 7)
        assertEquals(mapOf("op" to stepSource(step)), fact.refs)
        assertEquals("""{"kind":"step.started","op":"o2","version":7,"write":true}""", storedRunEvent(fact, mapOf("op" to "o2")).toString())
        assertEquals("run.created", saveFact(null, RunStatus.Running, 1, 4).kind)
        assertEquals("run.paused", saveFact(RunStatus.Running, RunStatus.Waiting, 2, null).kind)
        assertEquals("run.resumed", saveFact(RunStatus.Waiting, RunStatus.Running, 3, null).kind)
        assertEquals("run.checkpoint", saveFact(RunStatus.Running, RunStatus.Running, 4, null).kind)
        assertEquals("run.finished", saveFact(RunStatus.Waiting, RunStatus.Finished, 5, null).kind)
    }

    @Test
    fun `a crashed durable step reads incomplete, reconcile, with the started write uncertain`() {
        val crashed = record(created, event("step.started", "op" to "o1", "version" to 2, "write" to true))
        val shown = runRecordJson("run-1", "aa6c3438-f92d-455a-84c3-7347b68ef07a", COVERAGE_FROM_CREATION, listOf(
            StoredRunEvent(0, 1000, storedRunEvent(saveFact(null, RunStatus.Running, 1, null), emptyMap())),
            StoredRunEvent(1, 1001, storedRunEvent(stepFact("step.started", StepKey("o", 0), JsonNull, 2), mapOf("op" to "o1"))),
        ), RecordLiveness(false, false, false))
        assertEquals(
            """{"summary":{"status":"incomplete","lastCode":null,"next":"reconcile","uncertain":["o1"]},""" +
                """"read":{"atMs":0,"leaseLive":false,"stepLeaseLive":false,"awaitingDecision":false,""" +
                """"approvalExpired":false,"runFinished":false},""" +
                """"format":2,"table":2,"recordId":"aa6c3438-f92d-455a-84c3-7347b68ef07a","coverage":"fromCreation","through":1,""" +
                """"events":[{"seq":0,"atMs":1000,"kind":"run.created","version":1,"status":"Running"},""" +
                """{"seq":1,"atMs":1001,"kind":"step.started","op":"o1","version":2,"write":true}]}""",
            shown.toString(),
        )
        assertEquals(summary(crashed), shown["summary"])
        val live = summary(crashed, RecordLiveness(leaseLive = true, stepLeaseLive = false, awaitingDecision = false))
        assertEquals("running" to "wait", live.text("status") to live.text("next"))
    }

    @Test
    fun `the summary follows reconcile, wait, done, inspect, resume, decide, resume or inspect after a failure, done`() {
        fun outcome(record: JsonObject, live: RecordLiveness = RecordLiveness(false, false, false)) =
            summary(record, live).let { Triple(it.text("status"), it.text("next"), it.text("lastCode")) }
        val step = event("step.started", "op" to "o1", "version" to 2, "write" to true)
        val done = event("step.completed", "op" to "o1", "version" to 3, "write" to true)
        assertEquals(Triple("returned", "done", null), outcome(record(created, step, done, event("run.returned", "version" to 3))))
        assertEquals(Triple("finished", "done", null), outcome(record(created, step, done, event("run.finished", "version" to 4))))
        assertEquals(Triple("incomplete", "resume", null), outcome(record(created, step, done)))
        assertEquals(Triple("running", "wait", null), outcome(record(created, step, done), RecordLiveness(true, false, false)))
        assertEquals(Triple("incomplete", "inspect", null), outcome(record(coverage = COVERAGE_LEGACY)))
        assertEquals(Triple("finished", "done", null), outcome(record(coverage = COVERAGE_LEGACY), RecordLiveness(false, false, false, runFinished = true)))
        assertEquals(
            Triple("failed", "resume", "KAIT-E301"),
            outcome(record(created, event("run.failed", "version" to 1, "code" to "KAIT-E301"))),
        )
        assertEquals(
            Triple("failed", "inspect", "OTHER"),
            outcome(record(created, event("run.failed", "version" to 1, "code" to "OTHER"))),
        )
        val requested = event("approval.requested", "op" to "o1", "approval" to "a1", "version" to 2)
        val paused = record(created, event("run.paused", "version" to 2), requested, event("run.returned", "version" to 2))
        assertEquals(Triple("paused", "decide", null), outcome(paused, RecordLiveness(false, false, true)))
        assertEquals(Triple("paused", "resume", null), outcome(paused))
        val retried = record(
            created, event("model.started", "call" to call, "step" to 0),
            event("attempt.started", "call" to call, "attempt" to 1, "target" to "model"),
            event("attempt.failed", "call" to call, "attempt" to 1, "target" to "model", "durationMs" to 4, "code" to "KAIT-E302", "status" to 429),
            event("retry.scheduled", "call" to call, "attempt" to 2, "delayMs" to 100, "source" to "header", "code" to "KAIT-E302"),
            event("attempt.started", "call" to call, "attempt" to 2, "target" to "model"),
            event("attempt.completed", "call" to call, "attempt" to 2, "target" to "model", "durationMs" to 5),
            event("model.completed", "call" to call, "step" to 0, "inputTokens" to 10, "outputTokens" to 2),
            event("run.returned", "version" to 1),
        )
        assertEquals(Triple("returned", "done", null), outcome(retried))
    }

    @Test
    fun `a write that reached its handler stays uncertain until its call ends with an outcome, and Unknown keeps it`() {
        val executing = arrayOf(created, proposed(), moved("Proposed", "GateAllowed", "Authorized"), moved("Authorized", "HandlerCalled", "Executing"))
        assertEquals(JsonArray(listOf(JsonPrimitive("o1"))), summary(record(*executing))["uncertain"])
        assertEquals(
            JsonArray(listOf(JsonPrimitive("o1"))),
            summary(record(*executing, moved("Executing", "EndedUnknown", "Unknown"), event("run.returned", "version" to 1)))["uncertain"],
        )
        val confirmed = summary(record(*executing, moved("Executing", "EndedCompleted", "Confirmed"), event("run.returned", "version" to 1)))
        assertEquals(JsonArray(emptyList()), confirmed["uncertain"])
        assertEquals("done", confirmed.text("next"))
        val read = summary(record(created, proposed(write = false), moved("Proposed", "GateAllowed", "Authorized"), moved("Authorized", "HandlerCalled", "Executing")))
        assertEquals(JsonArray(emptyList()), read["uncertain"])
        val stepped = record(
            created, event("step.started", "op" to "o2", "version" to 2, "write" to true),
            event("step.started", "op" to "o1", "version" to 3, "write" to true),
            proposed(), moved("Proposed", "GateAllowed", "Authorized"), moved("Authorized", "HandlerCalled", "Executing"),
            moved("Executing", "EndedCompleted", "Confirmed"),
        )
        assertEquals(JsonArray(listOf(JsonPrimitive("o2"), JsonPrimitive("o1"))), summary(stepped)["uncertain"])
        assertNull(summary(stepped)["lastCode"]?.takeUnless { it is JsonNull })
    }

    @Test
    fun `a call that never ended is settled by a completed call with its key or the end of its step, and by nothing else`() {
        fun id(number: Int) = "33333333-3333-4333-8333-33333333333$number"
        fun call(number: Int, vararg ends: Pair<String, String>, op: String = "o1", key: String? = "k1", within: String? = null): List<JsonObject> {
            fun with(event: JsonObject, field: String, value: String?) = if (value == null) event else JsonObject(event + (field to JsonPrimitive(value)))
            fun move(from: String, on: String, to: String) =
                event("tool.moved", "op" to op, "call" to id(number), "traversal" to id(number + 5), "from" to from, "event" to on, "to" to to)
            return listOf(
                with(event("tool.proposed", "op" to op, "call" to id(number), "traversal" to id(number + 5), "write" to true), "within", within),
                move("Proposed", "GateAllowed", "Authorized"),
                with(move("Authorized", "HandlerCalled", "Executing"), "key", key),
            ) + ends.map { (on, to) -> move("Executing", on, to) }
        }
        fun uncertain(vararg events: List<JsonObject>) =
            (summary(record(created, *events.flatMap { it }.toTypedArray()))["uncertain"] as JsonArray).map { it.jsonPrimitive.content }
        val completed = "EndedCompleted" to "Confirmed"

        assertEquals(emptyList(), uncertain(call(1), call(2, completed)))
        assertEquals(emptyList(), uncertain(call(1), call(2, completed, op = "o2")), "the same write at another position")
        assertEquals(listOf("o1"), uncertain(call(1), call(2, completed, key = "k2")), "another write at the same position")
        assertEquals(listOf("o1"), uncertain(call(1, key = null), call(2, completed, key = null)), "without a key nothing says it is the same write")
        for (end in listOf("EndedFailed" to "Failed", "EndedRejected" to "Denied", "EndedCancelled" to "Cancelled", "EndedUnknown" to "Unknown")) {
            assertEquals(listOf("o1"), uncertain(call(1), call(2, end)), end.first)
        }
        assertEquals(listOf("o1"), uncertain(call(2, completed), call(1)), "a call after the completed one is uncertain itself")

        val started = listOf(event("step.started", "op" to "o3", "version" to 2, "write" to true))
        for (kind in listOf("step.completed", "step.failed")) {
            val ended = listOf(event(kind, "op" to "o3", "version" to 3, "write" to true))
            assertEquals(emptyList(), uncertain(started, call(1, within = "o3"), ended), kind)
            assertEquals(listOf("o1"), uncertain(started, call(1), ended), kind)
            assertEquals(listOf("o1"), uncertain(started, call(1, within = "o4"), ended), kind)
        }
        assertEquals(listOf("o3", "o1"), uncertain(started, call(1, within = "o3")))
    }

    @Test
    fun `a child's write is uncertain from its unknown outcome until a later event says what it came to`() {
        val run = childRunId("run-1", 0, 0)
        val childRecord = UUID.randomUUID().toString()
        fun wrote(outcome: String, step: String = "tool-call:0:0") = event(
            "child.write", "op" to "o1", "childRecordId" to childRecord, "childRun" to run, "tool" to "reserve", "childStep" to step,
            "outcome" to outcome,
        )
        val linked = event("child.linked", "op" to "o1", "childRecordId" to childRecord)
        val failed = event("run.failed", "version" to 3, "code" to "KAIT-E126")

        // A record written before child writes were recorded reads as it did.
        assertEquals("resume", summary(record(created, linked, failed)).text("next"))
        assertNull(summary(record(created, linked, failed))["childWrites"])
        val open = summary(record(created, linked, wrote("Unknown"), wrote("Unknown", "tool-call:1:0"), wrote("Completed"), failed))
        assertEquals("reconcile", open.text("next"))
        assertEquals(JsonArray(listOf(JsonPrimitive("o1"))), open["uncertain"])
        assertEquals("tool-call:1:0", (open["childWrites"] as JsonArray).single().jsonObject.text("step"))
        val live = summary(record(created, linked, wrote("Unknown"), failed), RecordLiveness(true, false, false))
        assertEquals("wait", live.text("next"))
        assertEquals("resume", summary(record(created, linked, wrote("Unknown"), wrote("Failed"), failed)).text("next"))
        for ((field, bad) in listOf("childRun" to "customer-7", "tool" to "reserve the lamp", "childStep" to "charge-card")) {
            val event = JsonObject(wrote("Unknown") + (field to JsonPrimitive(bad)))
            val message = refused(record(created, linked, event)).message!!
            assertTrue(field in message && bad !in message, message)
        }
    }
}
