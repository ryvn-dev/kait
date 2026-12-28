@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog.host

import ai.koog.prompt.executor.clients.LLMClientException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.InterruptedWriteRecorder
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.proofs.capability.BookingInput
import dev.ryvn.kait.proofs.capability.Traveler
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TripDeskTest {
    private val weatherAndHold = calls(
        call("c1", "weather", """{"city":"Paris"}"""),
        call("c2", "hold_seat", """{"flight":"KL123","seats":2}"""),
    )

    @Test
    fun theCapabilityAnswerReachesTheKoogOutput() = runTest {
        val fixture = Fixture()
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, weatherAndHold, answer("Fly KL123 to Paris on Friday"))
            .on(DESK_PROMPT_ID, echoPlan())

        val output = fixture.desk.agent(executor, testModel, installFeatures = events.install).run("A weekend in Paris for two")

        assertEquals("Desk: Travel desk plan: Fly KL123 to Paris on Friday", output)
        assertEquals(listOf("Paris"), fixture.weatherCalls)
        assertEquals(listOf("hold:ada:KL123"), fixture.holds.map { it.second })
        val plan = events.plans.single()
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Completed), plan.toolResults.map { it.outcome })
        assertEquals(
            listOf("sunny in Paris", "held 2 on KL123"),
            executor.promptsFor(CAPABILITY_PROMPT_ID)[1].toolResults().map { it.text() },
        )
    }

    @Test
    fun koogEventsSeeTheCapabilitysModelCallsButNotItsToolCalls() = runTest {
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, weatherAndHold, answer("Fly KL123"))
            .on(DESK_PROMPT_ID, calls(call("d1", "book_flight", """{"flight":"KL123","seats":2}""")), echoToolResult())

        Fixture().desk.agent(executor, testModel, installFeatures = events.install).run("Paris")

        assertEquals(listOf(CAPABILITY_PROMPT_ID, CAPABILITY_PROMPT_ID, DESK_PROMPT_ID, DESK_PROMPT_ID), events.llmCalls)
        assertEquals(listOf("book_flight"), events.toolStarts)
    }

    @Test
    fun aDeniedKaitWriteNeverRunsAndKoogSeesTheDenial() = runTest {
        val fixture = Fixture()
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Book KL123 for five"))
            .on(DESK_PROMPT_ID, calls(call("d1", "book_flight", """{"flight":"KL123","seats":5}""")), echoToolResult())

        val output = fixture.desk.agent(executor, testModel, installFeatures = events.install).run("Paris for five")

        assertTrue(fixture.bookings.isEmpty())
        val (tool, error) = events.toolFailures.single()
        assertEquals("book_flight", tool)
        assertIs<ToolDeniedException>(error)
        assertEquals("ada may book at most 2 seats, not 5", error.reason)
        val result = executor.promptsFor(DESK_PROMPT_ID)[1].toolResults().single()
        assertTrue(result.isError)
        assertContains(result.text(), "was denied: ada may book at most 2 seats, not 5")
        assertContains(output, "was denied")
    }

    @Test
    fun aKaitWriteRunsWithItsDeclaredIdempotencyKey() = runTest {
        val fixture = Fixture()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Book KL123 for two"))
            .on(DESK_PROMPT_ID, calls(call("d1", "book_flight", """{"flight":"KL123","seats":2}""")), echoToolResult())

        val output = fixture.desk.agent(executor, testModel).run("Paris for two")

        val booking = fixture.bookings.single()
        assertEquals("KL123" to 2, booking.flight to booking.seats)
        assertEquals("booking:ada:KL123", booking.key)
        assertEquals("Desk: booked 2 on KL123", output)
    }

    @Test
    fun cancellingTheKoogRunCancelsTheCapabilityAndRecordsItsStartedWrite() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelled: Throwable? = null
        val fixture = Fixture(hold = { _, _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } catch (e: CancellationException) {
                cancelled = e
                throw e
            }
        })
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, calls(call("c1", "hold_seat", """{"flight":"KL123","seats":2}""")))
        val interrupted = mutableListOf<ToolResult>()
        val agent = fixture.desk.agent(executor, testModel)

        val run = launch {
            withContext(InterruptedWriteRecorder { _, result -> interrupted += result }) { agent.run("Paris") }
        }
        started.await()
        run.cancelAndJoin()

        assertNotNull(cancelled)
        val unknown = interrupted.single()
        assertEquals(ToolCallOutcome.Unknown, unknown.outcome)
        assertContains(unknown.text, "It is not known whether this was done")
        assertTrue(executor.promptsFor(DESK_PROMPT_ID).isEmpty())
    }

    @Test
    fun aKoogToolFailureInsideTheCapabilityIsAKaitToolFailureNotACrash() = runTest {
        val events = KoogEvents()
        val fixture = Fixture(weather = { throw IllegalStateException("weather service down") })
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, calls(call("c1", "weather", """{"city":"Paris"}""")), answer("Pack an umbrella"))
            .on(DESK_PROMPT_ID, echoPlan())

        val output = fixture.desk.agent(executor, testModel, installFeatures = events.install).run("Paris")

        assertEquals("Desk: Travel desk plan: Pack an umbrella", output)
        val failed = events.plans.single().toolResults.single()
        assertEquals(ToolCallOutcome.Failed, failed.outcome)
        assertEquals("Error: Tool 'weather' failed: weather service down", failed.text)
        assertTrue(executor.promptsFor(CAPABILITY_PROMPT_ID)[1].toolResults().single().isError)
    }

    @Test
    fun aKoogExceptionFromTheCapabilityReachesTheKoogCallerAsItsOwnType() = runTest {
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, fails(LLMClientException("scripted", "invalid api key")))

        val error = assertFailsWith<LLMClientException> { Fixture().desk.agent(executor, testModel).run("Paris") }

        assertContains(error.message.orEmpty(), "invalid api key")
        assertTrue(executor.promptsFor(DESK_PROMPT_ID).isEmpty())
    }

    @Test
    fun theCapabilityAlsoRunsFromAKoogToolInsideKoogsToolLoop() = runTest {
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Fly KL123"), answer("Take the train instead"))
            .on(DESK_PROMPT_ID, calls(call("d1", "plan_trip", """{"request":"Paris without flying"}""")), echoToolResult())

        val output = Fixture().desk.agent(executor, testModel, installFeatures = events.install).run("Paris")

        assertEquals("Desk: Take the train instead", output)
        assertEquals(listOf("plan_trip"), events.toolStarts)
        assertContains(executor.promptsFor(CAPABILITY_PROMPT_ID)[1].messages.last().textContent(), "Paris without flying")
    }

    @Test
    fun aCrashedKaitWriteReachesKoogAsAnUnknownOutcomeUnderItsKey() = runTest {
        val crashing = ToolsBuilder<Traveler>().apply {
            writeTool<BookingInput>(
                name = "rebook_flight",
                description = "Move a booking to another flight.",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, who -> "rebook:${who.name}:${input.flight}" },
            ) { _: BookingInput, _, _ -> throw IOException("airline connection reset") }
        }.build()
        val events = KoogEvents()
        val executor = ScriptedExecutor()
            .on(CAPABILITY_PROMPT_ID, answer("Rebook onto KL124"))
            .on(DESK_PROMPT_ID, calls(call("d1", "rebook_flight", """{"flight":"KL124","seats":2}""")), echoToolResult())

        Fixture(extraKaitTools = crashing).desk.agent(executor, testModel, installFeatures = events.install).run("Paris")

        val error = assertIs<UnknownToolOutcomeException>(events.toolFailures.single().second)
        assertEquals("rebook:ada:KL124", error.intentId)
        assertIs<IOException>(error.cause)
        assertTrue(executor.promptsFor(DESK_PROMPT_ID)[1].toolResults().single().isError)
    }
}
