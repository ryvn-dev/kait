@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import ai.koog.agents.core.tools.ToolException.ValidationFailure
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.WriteRepeat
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

private const val TOLD_UNKNOWN = "Error: It is not known whether this was done: it may have taken effect, or it may not. Do not do it again. " +
    "Tell the user that it is not known whether it was done, and that it has to be checked. " +
    "Do not say that it was processed or started."

private suspend fun ToolPort.callTool(name: String, arguments: JsonObject, step: Int = 0, index: Int = 0): ToolResult =
    call(ToolCall("call-$name", name, arguments), step, index)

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

        val result = port.callTool("weather", taipei)

        assertEquals("sunny in Taipei", result.text)
        assertEquals(ToolCallOutcome.Completed, result.outcome)
        assertFalse(result.isError)
        assertEquals(CityArgs("Taipei"), weather.calls.single().first)
    }

    @Test
    fun aDeniedWriteNeverReachesTheKoogTool() = runTest {
        val book = bookTool()
        val port = koogToolPort("guest", runId = "run-1") {
            write(
                book,
                allow = { args, user -> if (user == "admin") ToolDecision.Allow else ToolDecision.Deny("${args.flight} needs an admin") },
                repeat = WriteRepeat.NewWrite,
            )
        }

        val result = port.callTool("book", booking)

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertTrue(result.isError)
        assertEquals("Error: tool call denied: BR198 needs an admin", result.text)
        assertTrue(book.calls.isEmpty())
    }

    @Test
    fun theOperationIdComesFromTheCallersStepAndIndexSoAReplayRepeatsIt() = runTest {
        val book = bookTool()
        val keyedBook = bookTool()
        val port = koogToolPort(Unit, runId = "run-7") {
            write(book, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }
        val keyedPort = koogToolPort(Unit, runId = "run-8") {
            write(keyedBook, allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { args, _ -> "booking-${args.flight}" })
        }
        val call = ToolCall("call_a", "book", booking)

        val first = port.call(call, step = 2, index = 1)
        val replay = port.call(call, step = 2, index = 1)
        port.call(call, step = 3, index = 0)
        keyedPort.call(call, step = 0, index = 0)

        assertEquals("call_a", first.toolCallId)
        assertEquals(first, replay)
        val (firstMetadata, replayMetadata, nextMetadata) = book.calls.map { it.second }
        assertEquals("run-7:2:1", firstMetadata.kaitOperationId)
        assertEquals("run-7:2:1", firstMetadata.kaitIdempotencyKey)
        assertEquals("run-7:2:1", replayMetadata.kaitOperationId)
        assertEquals("run-7:2:1", replayMetadata.kaitIdempotencyKey)
        assertEquals("run-7:3:0", nextMetadata.kaitOperationId)
        val declared = keyedBook.calls.single().second
        assertEquals("run-8:0:0", declared.kaitOperationId)
        assertEquals("booking-BR198", declared.kaitIdempotencyKey)
    }

    @Test
    fun aRunIdIsRequiredAndArgumentsThatWereNotJsonAreRejectedUnrun() = runTest {
        val book = bookTool()
        assertFailsWith<IllegalArgumentException> { koogToolPort(Unit, runId = " ") { write(book, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) } }
        val port = koogToolPort(Unit, runId = "run-1") { write(book, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) }

        assertFailsWith<IllegalArgumentException> { port.call(ToolCall("call_a", "book", booking), step = 0, index = -1) }
        val result = port.call(ToolCall("call_b", "book", JsonObject(emptyMap()), argumentsError = "Unexpected end of input"), step = 0, index = 0)

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertEquals("call_b", result.toolCallId)
        assertTrue("not valid JSON" in result.text, result.text)
        assertTrue(book.calls.isEmpty())
    }

    @Test
    fun aReadThatThrowsFailsAndMayBeRetried() = runTest {
        val port = koogToolPort(Unit, runId = "run-1") { read(weatherTool { error("weather service down") }) }

        val result = port.callTool("weather", taipei)

        assertEquals(ToolCallOutcome.Failed, result.outcome)
        assertEquals("Error: Tool 'weather' failed: weather service down", result.text)
    }

    @Test
    fun aWriteThatCrashesHasAnUnknownOutcomeNeverAFailure() = runTest {
        val crash = koogToolPort(Unit, runId = "run-2") {
            write(bookTool { throw IllegalStateException("socket closed") }, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }
        val koogValidation = koogToolPort(Unit, runId = "run-3") {
            write(bookTool { throw ValidationFailure("no such flight") }, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }

        val crashed = crash.callTool("book", booking)
        val invalid = koogValidation.callTool("book", booking)

        assertEquals(ToolCallOutcome.Unknown, crashed.outcome)
        assertTrue(crashed.isError)
        assertEquals(TOLD_UNKNOWN, crashed.text)
        assertEquals(ToolCallOutcome.Unknown, invalid.outcome)
    }

    @Test
    fun aWriteThatThrowsKaitToolExceptionFailedWithNoEffect() = runTest {
        val port = koogToolPort(Unit, runId = "run-1") {
            write(bookTool { throw ToolException("book", "flight is full, nothing was booked") }, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }

        val result = port.callTool("book", booking)

        assertEquals(ToolCallOutcome.Failed, result.outcome)
        assertTrue("flight is full" in result.text)
    }

    @Test
    fun aWriteThatTimesOutHasAnUnknownOutcomeAndATimedOutReadFails() = runTest {
        val port = koogToolPort(Unit, runId = "run-4", toolTimeout = 1.seconds) {
            write(bookTool { awaitCancellation() }, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
            read(weatherTool { delay(10.seconds); "late" })
        }

        val write = port.callTool("book", booking, step = 0, index = 0)
        val read = port.callTool("weather", taipei, step = 0, index = 1)

        assertEquals(ToolCallOutcome.Unknown, write.outcome)
        assertEquals(TOLD_UNKNOWN, write.text)
        assertEquals(ToolCallOutcome.Failed, read.outcome)
        assertTrue("timed out" in read.text)
    }

    @Test
    fun argumentsThatDoNotDecodeNeverRunTheKoogTool() = runTest {
        val weather = weatherTool()
        val book = bookTool()
        val port = koogToolPort(Unit, runId = "run-1") {
            read(weather)
            write(book, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }
        val wrong = buildJsonObject { put("town", "Taipei") }

        val read = port.callTool("weather", wrong)
        val write = port.callTool("book", wrong)

        assertEquals(ToolCallOutcome.Failed, read.outcome)
        assertTrue("was not run" in read.text)
        assertEquals(ToolCallOutcome.Rejected, write.outcome)
        assertTrue("fail closed" in write.text)
        assertTrue(weather.calls.isEmpty() && book.calls.isEmpty())
    }

    @Test
    fun anUnknownToolIsRejected() = runTest {
        val port = koogToolPort(Unit, runId = "run-1") { read(weatherTool()) }

        val result = port.callTool("teleport", JsonObject(emptyMap()))

        assertEquals(ToolCallOutcome.Rejected, result.outcome)
        assertEquals("Error: Unknown tool 'teleport'. Call one of: weather.", result.text)
    }

    @Test
    fun cancellingTheCallerCancelsTheKoogToolAndRecordsAStartedWriteAsUnknown() = runTest {
        var started = 0
        val port = koogToolPort(Unit, runId = "run-1") {
            write(bookTool { started++; awaitCancellation() }, allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
            read(weatherTool { started++; awaitCancellation() })
        }
        val recorded = mutableListOf<Pair<ToolCall, ToolResult>>()
        val recorder = InterruptedWriteRecorder { call, result -> recorded += call to result }

        val write = async(recorder, start = CoroutineStart.UNDISPATCHED) { port.callTool("book", booking, step = 1, index = 0) }
        write.cancel()
        val read = async(recorder, start = CoroutineStart.UNDISPATCHED) { port.callTool("weather", taipei, step = 1, index = 1) }
        read.cancel()

        assertEquals(2, started)
        assertFailsWith<CancellationException> { write.await() }
        assertFailsWith<CancellationException> { read.await() }
        val (call, result) = recorded.single()
        assertEquals("call-book", call.id)
        assertEquals("call-book", result.toolCallId)
        assertEquals(ToolCallOutcome.Unknown, result.outcome)
        assertEquals(TOLD_UNKNOWN, result.text)
    }

    @Test
    fun aKoogSimpleToolRunsButCannotSeeTheMetadata() = runTest {
        val port = koogToolPort(Unit, runId = "run-1") { read(EchoTool()) }

        assertEquals("echo Taipei", port.callTool("echo", taipei).text)
    }

    @Test
    fun theToolSpecsComeFromTheKoogDescriptors() {
        val port = koogToolPort(Unit, runId = "run-1") {
            read(weatherTool())
            write(bookTool(), allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite)
        }

        assertEquals(listOf("weather", "book"), port.tools.map { it.name })
        assertEquals("Current weather for a city", port.tools.first().description)
        assertEquals(KoogSchemas.toJsonSchema(weatherTool().descriptor), port.tools.first().parameters)
    }
}
