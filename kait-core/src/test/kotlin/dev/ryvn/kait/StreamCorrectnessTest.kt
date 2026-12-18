package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
data class CorrectnessSentiment(val label: String, val score: Double)

class StreamCorrectnessTest {
    @Test
    fun missingFieldIsExposedWithRawReply() = runTest {
        val raw = """{"label":"positive"}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify")
        }
        assertEquals("score", error.field)
        assertEquals(raw, error.rawReply)
        assertTrue(raw !in error.message!!)
    }

    @Test
    fun wrongTypeFieldIsExposedWithRawReply() = runTest {
        val raw = """{"label":"positive","score":"high"}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify")
        }
        assertEquals("score", error.field)
        assertEquals(raw, error.rawReply)
    }

    @Test
    fun domainFailureExposesRawReply() = runTest {
        val raw = """{"label":"positive","score":2.0}"""
        val model = FakeModel.scripted(raw, raw)
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<CorrectnessSentiment>("Classify") { "score out of range" }
        }
        assertEquals(StructuredOutputFailure.Domain, error.causeKind)
        assertEquals(raw, error.rawReply)
        assertTrue("score out of range" in error.message!!)
    }
}
