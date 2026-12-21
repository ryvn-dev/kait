package dev.ryvn.kait.docs.readme.booking

import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.openai.openAi
import kotlinx.serialization.Serializable

private val hotels = object {
    fun search(input: SearchHotels): String = "hotel-1 in ${input.city}"
}

private val bookings = object {
    fun createOnce(input: CreateBooking, key: String): String = "booked ${input.hotelId} ($key)"
}

// region booking
@Serializable
data class SearchHotels(val city: String, val checkIn: String, val checkOut: String)

@Serializable
data class CreateBooking(val hotelId: String, val totalUsd: Int)

data class ConfirmedOffer(val intentId: String, val hotelId: String, val totalUsd: Int)

data class BookingCaller(val confirmed: ConfirmedOffer?)

val bookingAgent = createAgent<BookingCaller> {
    model = openAi(model = "gpt-6-luna", apiKey = System.getenv("OPENAI_API_KEY"), reasoningEffort = "none")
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
// endregion
