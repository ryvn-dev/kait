package dev.ryvn.kait.examples.booking

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.StructuredResult
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.ApiKey
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.withBudget
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

@Serializable
data class CreateBooking(val hotelId: String, val totalUsd: Int)

/** The offer the user confirmed on screen, with an id the application minted for that confirmation. */
data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

/** Set by the application from the user's confirmation; the model never writes it. */
data class BookingCaller(val confirmed: ConfirmedOffer?)

@Serializable
data class BookingConfirmation(val hotelId: String, val bookingId: String, val status: String)

class Hotels {
    fun search(input: SearchHotels): String =
        "hotel-1 in ${input.city} for ${input.checkIn} to ${input.checkOut}, total 240 USD"
}

class Bookings {
    private val byKey = mutableMapOf<String, String>()
    var createdCount: Int = 0
        private set

    fun createOnce(input: CreateBooking, key: String): String =
        byKey.getOrPut(key) {
            createdCount++
            "booked ${input.hotelId} as booking-$createdCount ($key)"
        }
}

fun bookingAgent(
    chatModel: ChatModel,
    hotels: Hotels,
    bookings: Bookings,
): Agent<BookingCaller> = createAgent<BookingCaller> {
    model = chatModel
    systemPrompt = "Search before booking. Book only after the user confirms."
    tools {
        readTool<SearchHotels>("search_hotels", "Search hotels by city and dates") { input ->
            hotels.search(input)
        }
        writeTool<CreateBooking>(
            "create_booking", "Create a booking after the user confirms",
            allow = { input, caller ->
                val offer = caller.confirmed
                when {
                    offer == null -> ToolDecision.Deny("booking needs user confirmation")
                    input.hotelId != offer.hotelId || input.totalUsd != offer.totalUsd ->
                        ToolDecision.Deny("booking differs from the offer the user confirmed")
                    else -> ToolDecision.Allow
                }
            },
            idempotencyKey = { _, caller -> caller.confirmed?.intentId ?: "unconfirmed" },
        ) { input, _, key -> bookings.createOnce(input, key) }
    }
}

suspend fun book(
    agent: Agent<BookingCaller>,
    request: String,
    caller: BookingCaller,
    maxTokens: Int = 10_000,
): StructuredResult<BookingConfirmation> =
    withBudget(maxTokens = maxTokens) {
        agent.invokeStructured<BookingConfirmation>(request, context = caller)
    }

fun modelFromEnvironment(): ChatModel {
    val apiKey = ApiKey.fromEnv()
    if (apiKey != null) {
        return openAi(
            model = System.getenv("OPENAI_MODEL")?.takeIf { it.isNotBlank() } ?: "gpt-6-luna",
            apiKey = apiKey,
            reasoningEffort = "none",
        )
    }
    println("OPENAI_API_KEY is not set: using a scripted FakeModel.")
    return FakeModel.ofSteps(
        FakeStep.toolCall("search_hotels", buildJsonObject {
            put("city", "Taipei"); put("checkIn", "2027-01-10"); put("checkOut", "2027-01-12")
        }),
        FakeStep.toolCall("create_booking", buildJsonObject {
            put("hotelId", "hotel-1"); put("totalUsd", 240)
        }),
        FakeStep.reply("""{"hotelId":"hotel-1","bookingId":"booking-1","status":"confirmed"}"""),
    )
}

suspend fun main() {
    val bookings = Bookings()
    val agent = bookingAgent(modelFromEnvironment(), Hotels(), bookings)
    val result = book(
        agent,
        "Book hotel-1 in Taipei from 2027-01-10 to 2027-01-12 for 240 USD.",
        BookingCaller(ConfirmedOffer(intentId = "intent-1", hotelId = "hotel-1", totalUsd = 240)),
    )
    println(result.value)
    println("usage=${result.usage} runId=${result.runId} created=${bookings.createdCount}")
}
