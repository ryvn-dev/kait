@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.capability

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelPort
import dev.ryvn.kait.ModelPortRequest
import dev.ryvn.kait.ModelRefusalException
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolPort
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Usage
import kotlinx.serialization.Serializable

/** Who the trip is for: the typed context every tool of this capability is checked against. */
public class Traveler(
    /** Name used in idempotency keys and denial reasons. */
    public val name: String,
    /** Most seats this traveler may book or hold in one call. */
    public val maxSeats: Int,
)

/** Arguments of the `book_flight` tool. */
@Serializable
public class BookingInput(
    /** Flight number. */
    public val flight: String,
    /** Seats to book. */
    public val seats: Int,
)

/** Where `book_flight` writes; the host supplies it. */
public fun interface Bookings {
    /** Books [seats] on [flight] once per [idempotencyKey] and returns the confirmation. */
    public suspend fun book(flight: String, seats: Int, idempotencyKey: String): String
}

/** What [planTrip] produced: the model's answer, every tool result in call order, and the usage the model reported. */
public class TripPlan(
    /** The model's final answer. */
    public val answer: String,
    /** Tool results in the order the calls ran. */
    public val toolResults: List<ToolResult>,
    /** Summed usage of every model call that reported it. */
    public val usage: Usage,
)

/**
 * Kait tools this capability ships: `book_flight`, a write the traveler's seat limit allows or denies and keyed
 * `booking:<traveler>:<flight>`, so the same booking always carries the same key.
 */
public fun tripTools(bookings: Bookings): List<Tool> = ToolsBuilder<Traveler>().apply {
    writeTool<BookingInput>(
        name = "book_flight",
        description = "Book seats on a flight for the traveler.",
        allow = { input, traveler ->
            if (input.seats <= traveler.maxSeats) {
                ToolDecision.Allow
            } else {
                ToolDecision.Deny("${traveler.name} may book at most ${traveler.maxSeats} seats, not ${input.seats}")
            }
        },
        idempotencyKey = { input, traveler -> "booking:${traveler.name}:${input.flight}" },
    ) { input, _, key -> bookings.book(input.flight, input.seats, key) }
}.build()

/**
 * Plans a trip for [request] on any host's [model] and [tools]: asks the model, runs each tool it calls through the
 * port as step and index, and returns the first answer without tool calls. Throws [ModelRefusalException] when the
 * model refuses, and [MaxStepsExceededException] after [maxSteps] model calls.
 */
public suspend fun planTrip(model: ModelPort, tools: ToolPort, request: String, maxSteps: Int = 4): TripPlan {
    require(maxSteps > 0) { "maxSteps must be positive; pass how many model calls planTrip may make." }
    require(tools.guarantees.admission) {
        "planTrip calls write tools, so its ToolPort must run Tool.admit on every call; pass a port whose guarantees declare admission."
    }
    val messages = mutableListOf<Message>(Message.System(INSTRUCTIONS), Message.User(request))
    val results = mutableListOf<ToolResult>()
    val completed = mutableListOf<String>()
    var usage = Usage()
    for (step in 0 until maxSteps) {
        val response = model.complete(ModelPortRequest(messages.toList()).withTools(tools.tools))
        response.usage?.let { usage += it }
        response.refusal?.let { throw ModelRefusalException(it) }
        val reply = response.message
        messages += reply
        if (reply.toolCalls.isEmpty()) return TripPlan(reply.text, results.toList(), usage)
        reply.toolCalls.forEachIndexed { index, call ->
            val result = tools.call(call, step, index)
            results += result
            if (!result.isError) completed += call.name
            messages += Message.ToolOutput(call.id, result.text, result.isError, toolName = call.name)
        }
    }
    throw MaxStepsExceededException(maxSteps, usage, messages.toList(), completed.toList())
}

private const val INSTRUCTIONS =
    "You plan trips. Check the weather and hold seats with the tools, then answer with the plan in one sentence."
