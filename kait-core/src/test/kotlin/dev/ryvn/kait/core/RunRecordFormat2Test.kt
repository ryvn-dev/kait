@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.canonicalArgumentsHash
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What format 2 and move table 2 of a run record have that format 1 and table 1 have not, and what they refuse. */
class RunRecordFormat2Test {
    private val call = "11111111-1111-4111-8111-111111111111"
    private val traversal = "22222222-2222-4222-8222-222222222222"
    private val names = JsonArray(listOf(JsonPrimitive("find_hotel"), JsonPrimitive("book_hotel")))

    private fun event(kind: String, vararg fields: Pair<String, Any>): JsonObject = buildJsonObject {
        put("kind", kind)
        fields.forEach { (key, value) -> put(key, jsonOf(value)) }
    }

    private fun jsonOf(value: Any): JsonElement = when (value) {
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value.toLong())
        else -> error("unsupported $value")
    }

    private fun record(
        events: List<JsonObject>,
        format: Int = 2,
        table: Int = format,
        coverage: String = COVERAGE_FROM_CREATION,
    ): JsonObject =
        buildJsonObject {
            put("format", format)
            put("table", table)
            put("recordId", UUID.randomUUID().toString())
            put("coverage", coverage)
            put("through", events.size - 1)
            putJsonArray("events") {
                events.forEachIndexed { index, event ->
                    add(JsonObject(mapOf("seq" to JsonPrimitive(index), "atMs" to JsonPrimitive(1_000 + index)) + event))
                }
            }
        }

    private val created = event("run.created", "version" to 1)
    private val asked = event("model.started", "call" to call, "step" to 0)
    private val proposed = event("tool.proposed", "op" to "o1", "call" to call, "traversal" to traversal, "write" to true)
    private val stepStarted = event("step.started", "op" to "o1", "version" to 2, "write" to true)

    private fun moved(from: String, on: String, to: String) =
        event("tool.moved", "op" to "o1", "call" to call, "traversal" to traversal, "from" to from, "event" to on, "to" to to)

    private fun attempt(kind: String, number: Int, id: String? = null, vararg more: Pair<String, Any>) =
        event(kind, "call" to call, "attempt" to number, *listOfNotNull(id?.let { "attemptId" to it }, *more).toTypedArray())

    private fun started(number: Int, id: String? = null) = attempt("attempt.started", number, id, "target" to "model")

    private fun completed(number: Int, id: String? = null) =
        attempt("attempt.completed", number, id, "target" to "model", "durationMs" to 3)

    private fun failed(number: Int, id: String? = null) =
        attempt("attempt.failed", number, id, "target" to "model", "durationMs" to 3, "code" to "KAIT-E301")

    private fun scheduled(number: Int, id: String? = null) =
        attempt("retry.scheduled", number, id, "delayMs" to 5, "source" to "policy", "code" to "KAIT-E301")

    private fun replay(record: JsonObject) = replayRunRecord("run-1", record)

    private fun refused(record: JsonObject): String =
        assertFailsWith<KaitConfigurationException> { replay(record) }.also { assertEquals("KAIT-E228", it.code) }.message!!

    @Test
    fun `each field format 2 added is read in it with its values and refused in format 1 and with any other value`() {
        class Added(val field: String, val values: List<Any>, val wrong: Any, val before: List<JsonObject>, val event: JsonObject)

        val id = UUID.randomUUID().toString()
        val denied = moved("Proposed", "GateDenied", "Denied")
        val added = listOf(
            Added("status", listOf("Running", "Waiting"), "running", emptyList(), created),
            Added("openSteps", listOf(0, 2), -1, listOf(created), event("run.finished", "version" to 2)),
            Added("by", listOf("turn", "finishRun", "expiry", "scope"), "owner", listOf(created), event("run.finished", "version" to 2)),
            Added("offered", listOf(names), JsonPrimitive("find_hotel"), listOf(created), asked),
            Added("toolCalls", listOf(0, 3), "3", listOf(created, asked), event("model.completed", "call" to call, "step" to 0)),
            Added("attemptId", listOf(id), "1", listOf(created, asked), started(1)),
            Added("ownStep", listOf(true, false), "yes", listOf(created), proposed),
            Added(
                "reason", listOf("arguments", "unknownTool", "notOffered", "allow", "restriction", "limit", "approval", "stop"),
                "the customer is blocked", listOf(created, proposed), denied,
            ),
            Added("call", listOf(call), "call-1", listOf(created), stepStarted),
            Added(
                "by", listOf("owner", "other"), "turn", listOf(created, stepStarted),
                event("step.completed", "op" to "o1", "version" to 3, "write" to true),
            ),
            Added(
                "by", listOf("owner", "other"), "turn", listOf(created, stepStarted),
                event("step.failed", "op" to "o1", "version" to 3, "write" to true),
            ),
            Added("store", listOf(true, false), 1, listOf(created), event("error.raised", "code" to "OTHER")),
        )
        for (it in added) {
            fun with(value: Any, format: Int) = record(it.before + JsonObject(it.event + (it.field to jsonOf(value))), format)
            for (value in it.values) {
                replay(with(value, 2))
                assertTrue("has no field ${it.field}" in refused(with(value, 1)), "${it.event["kind"]} ${it.field}")
            }
            assertTrue("field ${it.field} " in refused(with(it.wrong, 2)), "${it.event["kind"]} ${it.field} ${it.wrong}")
        }
    }

    @Test
    fun `a request to stop names its ending and nothing else, and is no work of the run`() {
        fun asked(ending: Any) = event("run.stopRequested", "ending" to ending)
        val returned = event("run.returned", "version" to 1)
        for (ending in listOf("finish", "resumable")) {
            val replayed = replay(record(listOf(created, returned, asked(ending))))
            assertEquals(false, replayed.open, ending)
            assertTrue("which format 1 does not have" in refused(record(listOf(created, asked(ending)), format = 1)), ending)
        }
        assertTrue("field ending of kind run.stopRequested is not finish or resumable" in refused(record(listOf(created, asked("stopped")))))
        val withReason = JsonObject(asked("finish") + ("reason" to JsonPrimitive("the wrong customer")))
        assertTrue("kind run.stopRequested has no field reason" in refused(record(listOf(created, withReason))))
        val fromOutside = buildJsonObject {
            put("v", 1)
            put("kind", "run.stopRequested")
            putJsonObject("data") { put("ending", "finish") }
            putJsonObject("refs") {}
        }
        val refused = assertFailsWith<KaitConfigurationException> { runEventInput("run-1", UUID.randomUUID().toString(), fromOutside) }
        assertTrue("recorded only by the store" in refused.message!!)
    }

    @Test
    fun `a reason is for a call refused before its handler, not for one that ended otherwise`() {
        val failed = JsonObject(moved("Proposed", "EndedFailed", "Failed") + ("reason" to JsonPrimitive("allow")))
        assertTrue("was not refused" in refused(record(listOf(created, proposed, failed))))
    }

    @Test
    fun `a middleware may answer a call its child agent had started, and one that waits for a person, by table 2 only`() {
        val authorized = moved("Proposed", "GateAllowed", "Authorized")
        val paths = listOf(
            listOf(
                authorized, moved("Authorized", "HandlerCalled", "Executing"),
                moved("Executing", "AnsweredWithoutHandler", "Substituted"),
            ),
            listOf(
                moved("Proposed", "ApprovalNeeded", "AwaitingApproval"),
                moved("AwaitingApproval", "AnsweredWithoutHandler", "Substituted"),
            ),
        )
        for (path in paths) {
            val events = listOf(created, proposed) + path
            replay(record(events, table = 2))
            assertTrue("transition table 1 does not have" in refused(record(events, table = 1)))
        }
    }

    @Test
    fun `attempts with an id replay as they happened, side by side, past the end of their call or without an end`() {
        val (one, two, three) = List(3) { UUID.randomUUID().toString() }
        val answered = event("model.completed", "call" to call, "step" to 0)
        val events = listOf(
            created, asked, started(1, one), started(2, two), failed(2, two), scheduled(2, two), completed(1, one), started(3, three),
            answered, completed(3, three),
        )
        replay(record(events))
        replay(record(events.dropLast(1)))

        val open = listOf(created, asked, started(1, one), started(2, two))
        val wrong = mapOf(
            "starts the same attempt again" to started(3, two),
            "ends one that did not start" to completed(3, three),
            "retries one that did not start" to scheduled(3, three),
            "ends one under the number of another" to completed(2, one),
        )
        for ((what, event) in wrong) assertTrue("event 4 " in refused(record(open + event)), what)
        assertTrue("event 5 " in refused(record(open + completed(1, one) + failed(1, one))), "ends one twice")
    }

    @Test
    fun `an approval that was given may expire unused in format 2`() {
        fun decided(kind: String) = event(kind, "op" to "o1", "approval" to "a1", "version" to 2)
        val events = listOf(created, decided("approval.requested"), decided("approval.approved"), decided("approval.expired"))
        replay(record(events))
        assertTrue("event 3 " in refused(record(events, format = 1)))
        assertTrue("event 4 " in refused(record(events + decided("approval.expired"))))
        assertTrue("event 3 " in refused(record(events.take(2) + decided("approval.denied") + decided("approval.expired"))))
    }

    @Test
    fun `a record in a later format or table is refused naming both`() {
        assertTrue("format 3, and this version reads formats 1 to 2" in refused(record(listOf(created), format = 3, table = 2)))
        assertTrue("table 3, and this version reads tables 1 to 2" in refused(record(listOf(created), format = 2, table = 3)))
        assertTrue("format 0" in refused(record(listOf(created), format = 0, table = 1)))
    }

    @Test
    fun `an event is taken with a list of tool names and shows it, and with no other list`() {
        fun offered(value: JsonElement) = runEventInput("run-1", UUID.randomUUID().toString(), buildJsonObject {
            put("v", 1)
            put("kind", "model.started")
            putJsonObject("data") { put("call", call); put("step", 0); put("offered", value) }
            putJsonObject("refs") { }
        })
        assertEquals(names, storedRunEvent(offered(names), emptyMap())["offered"])
        val spoken = buildJsonObject { putJsonArray("names") { add(JsonPrimitive("find the hotel for Ann")) } }.getValue("names")
        val message = assertFailsWith<KaitConfigurationException> { offered(spoken) }.message!!
        assertTrue("offered" in message && "Ann" !in message, message)
    }

    private val document = buildJsonObject { put("name", "desk"); put("schemaVersion", 2) }
    private val configHash = canonicalArgumentsHash(document).removePrefix("sha256:")

    private fun used(config: JsonElement = JsonPrimitive(configHash), document: JsonElement? = this.document, more: String? = null) =
        runEventInput("run-1", UUID.randomUUID().toString(), buildJsonObject {
            put("v", 1)
            put("kind", "config.used")
            putJsonObject("data") { put("config", config); more?.let { put(it, 1) } }
            putJsonObject("refs") { document?.let { put("config", it) } }
        })

    @Test
    fun `the configuration a start or resume uses is an event of format 2 only, with the hash of its document`() {
        val event = event("config.used", "config" to configHash)
        replay(record(listOf(created, event)))
        assertTrue("event 1 is of kind config.used, which format 1 does not have" in refused(record(listOf(created, event), format = 1)))
        for (wrong in listOf(configHash.uppercase(), "sha256:$configHash", configHash.drop(1), "desk", 7)) {
            assertTrue("field config " in refused(record(listOf(created, event("config.used", "config" to wrong)))), "$wrong")
        }
        assertTrue("needs field config" in refused(record(listOf(created, event("config.used")))))
        assertTrue("has no field version" in refused(record(listOf(created, event("config.used", "config" to configHash, "version" to 1)))))
    }

    @Test
    fun `a configuration is taken with its document beside the event, which shows the hash only`() {
        val input = used()
        assertEquals(document, input.document)
        assertEquals(emptyMap(), input.refs)
        assertEquals(event("config.used", "config" to configHash), storedRunEvent(input, emptyMap()))
    }

    @Test
    fun `a configuration is refused without its document, or with another one, and no other kind takes a document`() {
        fun message(taking: () -> Any?): String = assertFailsWith<KaitConfigurationException> { taking() }.message!!
        assertTrue("refs.config" in message { used(document = null) })
        assertTrue("refs.config" in message { used(document = JsonPrimitive("desk")) })
        val other = message { used(document = buildJsonObject { put("name", "secret desk") }) }
        assertTrue("refs.config" in other && "secret" !in other, other)
        assertTrue("has no field step" in message { used(more = "step") })
        val asked = message {
            runEventInput("run-1", UUID.randomUUID().toString(), buildJsonObject {
                put("v", 1)
                put("kind", "model.started")
                putJsonObject("data") { put("call", call); put("step", 0) }
                putJsonObject("refs") { put("config", document) }
            })
        }
        assertTrue("refs names config" in asked, asked)
    }

    @Test
    fun `a run that stopped right after it named its configuration is resumed`() {
        val events = listOf(created, event("config.used", "config" to configHash))
        assertEquals("resume", replay(record(events)).summary(RecordLiveness(false, false, false))["next"]!!.jsonPrimitive.content)
    }

    @Test
    fun `what a mixed record says is the same whether it is read by table 1 or by table 2`() {
        val events = listOf(created, asked, started(1), completed(1), event("model.completed", "call" to call, "step" to 0), stepStarted)
        fun summary(format: Int) = replay(record(events, format)).summary(RecordLiveness(false, false, false))
        assertEquals(summary(1), summary(2))
        assertEquals("reconcile", summary(2)["next"]!!.jsonPrimitive.content)
    }
}
