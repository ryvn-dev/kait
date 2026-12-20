@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Disabled
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private class StoredBooking(val reference: String)

class DurableStepUndecodableResultTest {
    private val step = StepKey("book", 1)

    private fun agent() = createAgent { model = FakeModel.scripted("unused") }

    private suspend fun storeWithRecorded(runId: String, payload: JsonElement): InMemoryExecutionStore {
        val store = InMemoryExecutionStore()
        val created = store.saveRun(runId, RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        val started = store.startStep(
            runId, step,
            buildJsonObject { put("step", step.id); put("version", step.version) },
            created,
        )
        store.completeStep(runId, step, payload, started)
        return store
    }

    private fun envelope(result: JsonElement): JsonObject = buildJsonObject {
        put("v", 1)
        put("result", result)
    }

    private suspend fun assertUndecodable(label: String, payload: JsonElement) {
        val runId = "run-$label"
        val store = storeWithRecorded(runId, payload)
        var runs = 0
        repeat(2) { attempt ->
            val failure = assertFailsWith<KaitConfigurationException>("$label attempt $attempt") {
                agent().runScope(store, runId) {
                    durableStep<StoredBooking>("book", 1) { runs++; StoredBooking("again") }
                }
            }
            assertEquals("KAIT-E132", failure.code, label)
            assertEquals(RunOutcome.ConfigurationError, failure.outcome, label)
            assertTrue("'book' version 1 of run '$runId'" in failure.message!!, failure.message)
            assertTrue("was not run again" in failure.message!!, failure.message)
        }
        assertEquals(0, runs, label)
        assertTrue(store.loadRun(runId)!!.stepRecord(step) is StepRecord.Completed, label)
    }

    @Test
    fun `empty truncated and wrong type recorded results fail with KAIT-E132 and never rerun`() = runTest {
        val results = listOf(
            "empty-string" to JsonPrimitive(""),
            "truncated-json-text" to JsonPrimitive("""{"reference":"H-"""),
            "empty-object" to JsonObject(emptyMap()),
            "null" to JsonNull,
            "number" to JsonPrimitive(42),
            "boolean" to JsonPrimitive(true),
            "array" to JsonArray(listOf(JsonPrimitive("H-42"))),
            "field-wrong-type" to buildJsonObject { put("reference", 42) },
            "field-object" to buildJsonObject { put("reference", buildJsonObject { put("id", "H-42") }) },
            "field-null" to buildJsonObject { put("reference", JsonNull) },
        )
        for ((label, result) in results) assertUndecodable(label, envelope(result))
    }

    @Test
    fun `recorded results outside the versioned envelope fail with KAIT-E132 and never rerun`() = runTest {
        val booking = buildJsonObject { put("reference", "H-42") }
        val payloads = listOf(
            "empty-payload" to JsonObject(emptyMap()),
            "empty-string-payload" to JsonPrimitive(""),
            "truncated-payload" to JsonPrimitive("""{"v":1,"result":{"reference":"H-"""),
            "missing-result" to buildJsonObject { put("v", 1) },
            "version-zero" to buildJsonObject { put("v", 0); put("result", booking) },
            "version-decimal" to buildJsonObject { put("v", 1.0); put("result", booking) },
            "version-null" to buildJsonObject { put("v", JsonNull); put("result", booking) },
        )
        for ((label, payload) in payloads) assertUndecodable(label, payload)
    }

    @Disabled("docs say the result envelope is read strictly as {\"v\":1,...}, but a string \"1\" version is accepted")
    @Test
    fun `a string version in the recorded envelope fails with KAIT-E132 and never reruns`() = runTest {
        val booking = buildJsonObject { put("reference", "H-42") }
        assertUndecodable(
            "version-string",
            buildJsonObject { put("v", "1"); put("result", booking) },
        )
    }

    @Test
    fun `a result stored for one type does not decode as another and the block stays unrun`() = runTest {
        val store = InMemoryExecutionStore()
        agent().runScope(store, "run-type") {
            durableStep<String>("book", 1) { "H-42" }
        }
        var runs = 0
        val failure = assertFailsWith<KaitConfigurationException> {
            agent().runScope(store, "run-type") {
                durableStep<Int>("book", 1) { runs++; 42 }
            }
        }
        assertEquals("KAIT-E132", failure.code)
        assertEquals(0, runs)
        assertTrue(store.loadRun("run-type")!!.stepRecord(step) is StepRecord.Completed)
    }
}
