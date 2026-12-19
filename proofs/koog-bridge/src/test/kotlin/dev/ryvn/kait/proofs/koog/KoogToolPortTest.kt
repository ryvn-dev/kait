@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolException.ValidationFailure
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class KoogToolPortTest {
    private val taipei = buildJsonObject { put("city", "Taipei") }
    private val booking = buildJsonObject {
        put("flight", "BR198")
        put("seats", 2)
    }

    @Test
    fun anAdmittedReadRunsTheKoogToolAndCompletes() = runTest {
        val weather = weatherTool()
        val port = koogToolPort(Unit, runId = "run-1") { read(weather) }

        val result = port.call("weather", taipei)

        assertEquals("sunny in Taipei", result.text)
        assertEquals(ToolCallOutcome.Completed, result.outcome)
        assertFalse(result.isError)
        assertEquals(CityArgs("Taipei"), weather.calls.single().first)
    }

    @Test
    fun aDeniedWriteNeverReachesTheKoogTool() = runTest {
        val book = bookTool()
        val port = koogToolPort("guest") {
            write(book, allow = { args, user -> if (user == "admin") ToolDecision.Allow else ToolDecision.Deny("${args.flight} needs an admin") })
        }

        val result = port.call("book", booking)

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertTrue(result.isError)
        assertEquals("Error: tool call denied: BR198 needs an admin", result.text)
        assertTrue(book.calls.isEmpty())
    }

    @Test
    fun theKaitOperationIdAndIdempotencyKeyReachTheKoogToolMetadata() = runTest {
        val book = bookTool()
        val keyedBook = bookTool()
        val port = koogToolPort(Unit, runId = "run-7") {
            write(book, allow = { _, _ -> ToolDecision.Allow })
        }
        val keyedPort = koogToolPort(Unit, runId = "run-8") {
            write(keyedBook, allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { args, _ -> "booking-${args.flight}" })
        }

        port.call("book", booking)
        port.call("book", booking)
        keyedPort.call("book", booking)

        val (first, second) = book.calls.map { it.second }
        assertEquals("run-7:0", first.kaitOperationId)
        assertEquals("run-7:0", first.kaitIdempotencyKey)
        assertEquals("run-7:1", second.kaitOperationId)
        val declared = keyedBook.calls.single().second
        assertEquals("run-8:0", declared.kaitOperationId)
        assertEquals("booking-BR198", declared.kaitIdempotencyKey)
    }

    @Test
    fun aReadThatThrowsFailsAndMayBeRetried() = runTest {
        val port = koogToolPort(Unit) { read(weatherTool { error("weather service down") }) }

        val result = port.call("weather", taipei)

        assertEquals(ToolCallOutcome.Failed, result.outcome)
        assertEquals("Error: Tool 'weather' failed: weather service down", result.text)
    }

    @Test
    fun aWriteThatCrashesHasAnUnknownOutcomeNeverAFailure() = runTest {
        val crash = koogToolPort(Unit, runId = "run-2") {
            write(bookTool { throw IllegalStateException("socket closed") }, allow = { _, _ -> ToolDecision.Allow })
        }
        val koogValidation = koogToolPort(Unit, runId = "run-3") {
            write(bookTool { throw ValidationFailure("no such flight") }, allow = { _, _ -> ToolDecision.Allow })
        }

        val crashed = crash.call("book", booking)
        val invalid = koogValidation.call("book", booking)

        assertEquals(ToolCallOutcome.Unknown, crashed.outcome)
        assertTrue(crashed.isError)
        assertTrue("KAIT-E123" in crashed.text && "run-2:0" in crashed.text, crashed.text)
        assertEquals(ToolCallOutcome.Unknown, invalid.outcome)
    }

    @Test
    fun aWriteThatThrowsKaitToolExceptionFailedWithNoEffect() = runTest {
        val port = koogToolPort(Unit) {
            write(bookTool { throw ToolException("book", "flight is full, nothing was booked") }, allow = { _, _ -> ToolDecision.Allow })
        }

        val result = port.call("book", booking)

        assertEquals(ToolCallOutcome.Failed, result.outcome)
        assertTrue("flight is full" in result.text)
    }

    @Test
    fun aWriteThatTimesOutHasAnUnknownOutcomeAndATimedOutReadFails() = runTest {
        val port = koogToolPort(Unit, runId = "run-4", toolTimeout = 1.seconds) {
            write(bookTool { awaitCancellation() }, allow = { _, _ -> ToolDecision.Allow })
            read(weatherTool { delay(10.seconds); "late" })
        }

        val write = port.call("book", booking)
        val read = port.call("weather", taipei)

        assertEquals(ToolCallOutcome.Unknown, write.outcome)
        assertTrue("run-4:0" in write.text)
        assertEquals(ToolCallOutcome.Failed, read.outcome)
        assertTrue("timed out" in read.text)
    }

    @Test
    fun argumentsThatDoNotDecodeNeverRunTheKoogTool() = runTest {
        val weather = weatherTool()
        val book = bookTool()
        val port = koogToolPort(Unit) {
            read(weather)
            write(book, allow = { _, _ -> ToolDecision.Allow })
        }
        val wrong = buildJsonObject { put("town", "Taipei") }

        val read = port.call("weather", wrong)
        val write = port.call("book", wrong)

        assertEquals(ToolCallOutcome.Failed, read.outcome)
        assertTrue("was not run" in read.text)
        assertEquals(ToolCallOutcome.Rejected, write.outcome)
        assertTrue("fail closed" in write.text)
        assertTrue(weather.calls.isEmpty() && book.calls.isEmpty())
    }

    @Test
    fun anUnknownToolIsRejected() = runTest {
        val port = koogToolPort(Unit) { read(weatherTool()) }

        val result = port.call("teleport", JsonObject(emptyMap()))

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertEquals("Error: Unknown tool 'teleport'. Call one of: weather.", result.text)
    }

    @Test
    fun cancellingTheCallerCancelsTheKoogToolInsteadOfReturningAResult() = runTest {
        var started = false
        val port = koogToolPort(Unit) {
            write(bookTool { started = true; awaitCancellation() }, allow = { _, _ -> ToolDecision.Allow })
        }

        val call = async(start = CoroutineStart.UNDISPATCHED) { port.call("book", booking) }
        call.cancel()

        assertTrue(started)
        assertFailsWith<CancellationException> { call.await() }
    }

    @Test
    fun aKoogSimpleToolRunsButCannotSeeTheMetadata() = runTest {
        val port = koogToolPort(Unit) { read(EchoTool()) }

        assertEquals("echo Taipei", port.call("echo", taipei).text)
    }

    @Test
    fun theToolSpecsComeFromTheKoogDescriptors() {
        val port = koogToolPort(Unit) {
            read(weatherTool())
            write(bookTool(), allow = { _, _ -> ToolDecision.Allow })
        }

        assertEquals(listOf("weather", "book"), port.tools.map { it.name })
        assertEquals("Current weather for a city", port.tools.first().description)
        assertEquals(KoogSchemas.toJsonSchema(weatherTool().descriptor), port.tools.first().parameters)
    }
}
