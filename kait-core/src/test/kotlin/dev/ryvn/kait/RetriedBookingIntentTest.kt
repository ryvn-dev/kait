package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@Serializable
private data class BookRoom(val roomId: String, val requestId: String)

/** Minted by the application when the user confirms; the model never writes it. */
private data class BookingIntent(val intentId: String)

class RetriedBookingIntentTest {

    private class RoomBookings {
        private val byKey = ConcurrentHashMap<String, String>()
        val created = AtomicInteger()
        val keys = CopyOnWriteArrayList<String>()

        fun createOnce(key: String, input: BookRoom): String {
            keys += key
            return byKey.computeIfAbsent(key) { "booking-${created.incrementAndGet()} for ${input.roomId}" }
        }
    }

    private fun book(requestId: String) = FakeStep.toolCall(
        "book_room",
        buildJsonObject {
            put("roomId", "room-7")
            put("requestId", requestId)
        },
    )

    private fun bookingAgent(model: ChatModel, bookings: RoomBookings) = createAgent<BookingIntent> {
        this.model = model
        maxRetries = 0
        tools {
            writeTool<BookRoom>(
                "book_room",
                "Book a room",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, intent -> intent.intentId },
            ) { input, _, key -> bookings.createOnce(key, input) }
        }
    }

    @Test
    fun `a model minting a new request id for the same intent inside one run books once`() = runTest {
        val bookings = RoomBookings()
        val model = FakeModel.ofSteps(book("req-1"), book("req-2"), FakeStep.reply("booked"))

        bookingAgent(model, bookings).invoke("Book room 7.", context = BookingIntent("intent-1"))

        assertEquals(1, bookings.created.get())
        assertEquals(listOf("intent-1", "intent-1"), bookings.keys.toList())
    }

    @Test
    fun `a retried request in a new run with a new model request id books once`() = runTest {
        val bookings = RoomBookings()
        val intent = BookingIntent("intent-1")

        val first = bookingAgent(FakeModel.ofSteps(book("req-1"), FakeStep.reply("booked")), bookings)
            .invoke("Book room 7.", context = intent)
        val retry = bookingAgent(FakeModel.ofSteps(book("req-9"), FakeStep.reply("booked")), bookings)
            .invoke("Book room 7.", context = intent)

        assertNotEquals(first.runId, retry.runId)
        assertEquals(1, bookings.created.get())
        assertEquals(listOf("intent-1", "intent-1"), bookings.keys.toList())
    }
}
