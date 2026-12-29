@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.otel

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.opentelemetry.api.GlobalOpenTelemetry
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.TracerProvider
import io.opentelemetry.context.propagation.ContextPropagators
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the listener leaves to the application: a cancellation, the current span and the global OpenTelemetry. */
class OpenTelemetryListenerIsolationTest {
    private val recorder = SpanRecorder()

    private fun agent(
        model: ChatModel,
        tracer: Tracer = recorder.tracer,
        onListenerError: (Throwable) -> Unit = { throw AssertionError("the listener failed", it) },
        book: suspend (String) -> String = { "booked $it" },
    ): SimpleAgent = createAgent {
        this.model = model
        tools {
            writeTool<Booking>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
            ) { booking, _, _ -> book(booking.hotel) }
        }
        middleware { use(listenerMiddleware(openTelemetryListener(tracer, "openai", "booking-agent"), onListenerError = onListenerError)) }
    }

    @Test
    fun `a cancelled run ends cancelled and repeats nothing when the tracer throws at every span end`() = runTest {
        val ends = mutableListOf<String>()
        val broken = recorder.tracer.changingSpans { name, span ->
            EndObservedSpan(span) {
                ends += name
                throw IllegalStateException("end of $name")
            }
        }

        suspend fun cancelWaiting(
            expectedEnds: List<String>,
            expectedBookings: Int,
            build: (wait: suspend () -> Nothing) -> Pair<FakeModel, suspend (String) -> String>,
        ) {
            ends.clear()
            val reached = CompletableDeferred<Unit>()
            val bookings = AtomicInteger()
            val reported = mutableListOf<String>()
            val (model, book) = build {
                reached.complete(Unit)
                awaitCancellation()
            }
            val agent = agent(model, broken, onListenerError = { reported += it.message.orEmpty() }) {
                bookings.incrementAndGet()
                book(it)
            }
            var thrown: Throwable? = null
            val run = launch {
                try {
                    agent.invoke("Book it")
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            withTimeout(5.seconds) { reached.await() }
            run.cancel(CancellationException("the caller left"))
            run.join()

            assertTrue(run.isCancelled)
            assertEquals("the caller left", assertIs<CancellationException>(thrown).message)
            assertEquals(expectedEnds, ends)
            assertEquals(expectedEnds.map { "end of $it" }, reported)
            assertEquals(1, model.requests.size)
            assertEquals(expectedBookings, bookings.get())
        }

        cancelWaiting(listOf(RUN_SPAN), expectedBookings = 0) { wait -> FakeModel { wait() } to { "unreachable" } }
        cancelWaiting(listOf("chat", "execute_tool create_booking", RUN_SPAN), expectedBookings = 1) { wait ->
            FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")) to { wait() }
        }
    }

    private fun openTelemetryOver(tracer: Tracer) = object : OpenTelemetry {
        override fun getTracerProvider(): TracerProvider = object : TracerProvider {
            override fun get(instrumentationScopeName: String): Tracer = tracer
            override fun get(instrumentationScopeName: String, instrumentationScopeVersion: String): Tracer = tracer
        }

        override fun getPropagators(): ContextPropagators = ContextPropagators.noop()
    }

    @Test
    fun `the global OpenTelemetry sees no span and the caller's span stays current in the model and the tool`() {
        val global = SpanRecorder()
        val current = mutableListOf<Pair<String, String>>()
        suspend fun note(where: String) {
            current += "$where before a wait" to Span.current().spanContext.spanId
            delay(1.milliseconds)
            current += "$where after it" to Span.current().spanContext.spanId
        }
        val replies = ArrayDeque(listOf(bookingCall(), FakeStep.reply("done")))
        val scripted = FakeModel { request ->
            note("model")
            FakeModel.ofSteps(replies.removeFirst()).complete(request)
        }
        val agent = agent(scripted) {
            note("tool")
            "booked $it"
        }

        val request = recorder.tracer.spanBuilder("POST /booking").startSpan()
        try {
            GlobalOpenTelemetry.resetForTest()
            GlobalOpenTelemetry.set(openTelemetryOver(global.tracer))
            GlobalOpenTelemetry.getTracer("probe").spanBuilder("probe").startSpan().end()
            request.makeCurrent().use {
                runBlocking { assertEquals("done", agent.invoke("Book it").text) }
                current += "caller after the run" to Span.current().spanContext.spanId
            }
        } finally {
            GlobalOpenTelemetry.resetForTest()
            request.end()
        }

        assertEquals(listOf("probe"), global.spans.map { it.name })
        assertEquals(
            listOf("model before a wait", "model after it", "tool before a wait", "tool after it", "model before a wait", "model after it", "caller after the run"),
            current.map { it.first },
        )
        assertEquals(setOf(request.spanContext.spanId), current.map { it.second }.toSet(), "$current")
        assertEquals(listOf("chat", "execute_tool create_booking", "chat", RUN_SPAN, "POST /booking"), recorder.spans.map { it.name })
        assertEquals(request.spanContext.spanId, recorder.named(RUN_SPAN).single().parentSpanId)
    }
}
