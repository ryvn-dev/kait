package dev.ryvn.kait.examples.booking

import dev.ryvn.kait.BudgetExceededException
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BookingAgentTest {

    private fun script(): FakeModel = FakeModel.ofSteps(
        FakeStep.toolCall("search_hotels", buildJsonObject {
            put("city", "Taipei"); put("checkIn", "2027-01-10"); put("checkOut", "2027-01-12")
        }),
        FakeStep.toolCall("create_booking", buildJsonObject {
            put("hotelId", "hotel-1"); put("requestId", "req-1")
        }),
        FakeStep.reply("""{"hotelId":"hotel-1","bookingId":"booking-1","status":"confirmed"}"""),
    )

    @Test
    fun `confirmed booking returns a typed confirmation`() = runTest {
        val bookings = Bookings()
        val agent = bookingAgent(script(), Hotels(), bookings)

        val result = book(agent, "Book hotel-1, request req-1. I confirm.", BookingCaller(confirmed = true))

        assertEquals(BookingConfirmation("hotel-1", "booking-1", "confirmed"), result.value)
        assertEquals(1, bookings.createdCount)
    }

    @Test
    fun `unconfirmed booking is denied and never executed`() = runTest {
        val bookings = Bookings()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("create_booking", buildJsonObject {
                put("hotelId", "hotel-1"); put("requestId", "req-1")
            }),
            FakeStep.reply("""{"hotelId":"hotel-1","bookingId":"none","status":"denied"}"""),
        )
        val agent = bookingAgent(model, Hotels(), bookings)

        val result = book(agent, "Book hotel-1, request req-1.", BookingCaller(confirmed = false))

        assertEquals("denied", result.value.status)
        assertEquals(0, bookings.createdCount)
    }

    @Test
    fun `repeated confirmation with the same request id does not double book`() = runTest {
        val bookings = Bookings()
        val first = bookingAgent(script(), Hotels(), bookings)
        val second = bookingAgent(script(), Hotels(), bookings)

        book(first, "Book hotel-1, request req-1. I confirm.", BookingCaller(confirmed = true))
        val repeated = book(second, "Book hotel-1, request req-1. I confirm.", BookingCaller(confirmed = true))

        assertEquals("booking-1", repeated.value.bookingId)
        assertEquals(1, bookings.createdCount)
    }

    @Test
    fun `budget ceiling stops the booking run`() = runTest {
        val bookings = Bookings()
        val agent = bookingAgent(script(), Hotels(), bookings)

        assertFailsWith<BudgetExceededException> {
            book(agent, "Book hotel-1, request req-1. I confirm.", BookingCaller(confirmed = true), maxTokens = 10)
        }
        assertEquals(0, bookings.createdCount)
    }
}
