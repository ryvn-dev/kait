@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class TestClock(private var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    @Synchronized
    override fun instant(): Instant = now

    @Synchronized
    fun set(instant: Instant) {
        now = instant
    }
}

@Serializable
internal data class HotelSearch(val city: String)

@Serializable
internal data class BookingRequest(val hotel: String, val price: Int)

internal class Traveller(val principal: String, val bearerToken: String)

internal class HotelQuote(val version: String, val price: Int, val expiresAt: Instant)

internal val BOOK = StepKey("book", 1)

internal fun at(time: String): Instant = Instant.parse("2026-01-05T${time}:00Z")

internal fun planHotel(hotel: String = "hotel-1"): FakeStep =
    FakeStep.toolCall("create_booking", buildJsonObject { put("hotel", hotel) })

/** A booking service with counters and an authority list that tests change between processes. */
internal class BookingDesk {
    val searches = AtomicInteger()
    val bookings = AtomicInteger()
    val booked = CopyOnWriteArrayList<BookingRequest>()
    val keys = CopyOnWriteArrayList<String>()
    val mayBook = ConcurrentHashMap(mapOf("alice" to true))

    /** When set, a booking waits for it before booking, so racing resumers overlap without sleeping. */
    @Volatile
    var hold: CompletableDeferred<Unit>? = null

    /** A new agent, as a new process would build it; [permissive] lets everyone book and throws tool errors. */
    fun agent(chatModel: ChatModel, wallClock: Clock, permissive: Boolean = false): Agent<Traveller> = createAgent<Traveller> {
        model = chatModel
        clock = wallClock
        throwOnToolError = permissive
        tools {
            readTool<HotelSearch>("search_hotels", "Find hotels in a city") { _ ->
                searches.incrementAndGet()
                "hotel-1"
            }
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, traveller ->
                    if (permissive || mayBook[traveller.principal] == true) ToolDecision.Allow
                    else ToolDecision.Deny("booking authority revoked")
                },
                idempotencyKey = RepeatIsNewWrite,
            ) { request, _, key ->
                hold?.await()
                bookings.incrementAndGet()
                booked += request
                keys += key
                "booked ${request.hotel} for ${request.price}"
            }
        }
    }
}

/** The booking strategy both processes run: search and plan once, then book only after approval. */
internal suspend fun KaitRunScope<Traveller>.bookHotel(traveller: Traveller, quote: HotelQuote): ApprovalCall {
    val hotel = durableStep<String>("search", 1, boundTo = "search") {
        tools.call(ToolCall("search", "search_hotels", buildJsonObject { put("city", "Lisbon") }), step = 0, index = 0).text
    }
    val plan = durableStep<JsonObject>("plan", 1, boundTo = "plan") {
        model.complete(ModelPortRequest(listOf(Message.User("Book $hotel at the quoted price."))).withTools(tools.tools))
            .message.toolCalls.single().arguments
    }
    val arguments = buildJsonObject {
        put("hotel", plan.getValue("hotel").jsonPrimitive.content)
        put("price", JsonPrimitive(quote.price))
    }
    return callAfterApproval(
        id = BOOK.id,
        version = BOOK.version,
        toolName = "create_booking",
        arguments = arguments,
        principal = traveller.principal,
        tenant = "acme",
        domainVersion = quote.version,
        expiresAt = quote.expiresAt,
    )
}

internal fun bookingArguments(hotel: String, price: Int): JsonObject =
    buildJsonObject {
        put("hotel", hotel)
        put("price", price)
    }
