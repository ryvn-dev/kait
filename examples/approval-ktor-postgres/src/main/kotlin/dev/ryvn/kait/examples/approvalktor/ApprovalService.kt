@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approvalktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.ktor.Kait
import dev.ryvn.kait.ktor.kaitTurns
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.postgresql.ds.PGSimpleDataSource
import org.sqlite.SQLiteDataSource
import javax.sql.DataSource
import kotlin.time.Duration.Companion.minutes

/** The demo principal who asks for a booking and owns the turn. */
const val DEMO_REQUESTER: String = "requester"

/** The demo principal who approves bookings; the approver rule accepts only this one, never the requester. */
const val DEMO_APPROVER: String = "approver"

/** The header a demo request names its principal in. */
const val DEMO_USER_HEADER: String = "X-Demo-User"

/**
 * The principal of a demo request: one of the two demo principals named in [DEMO_USER_HEADER], or null (401). This
 * authenticates no one: anyone who can reach the port may send either name. A real service resolves the principal
 * from its own authentication (`principalId = { call -> call.principal<UserIdPrincipal>()?.name }` inside
 * `authenticate { }`).
 */
fun demoPrincipal(header: String?): String? = header?.takeIf { it == DEMO_REQUESTER || it == DEMO_APPROVER }

@Serializable
data class RoomSearch(val city: String)

@Serializable
data class RoomBooking(val hotelId: String, val checkIn: String, val nights: Int)

/** Who a request runs for; built from the authenticated principal, never from the request body. */
class Guest(val user: String)

/** What the agent's tools need of the booking system; in production a client of it. */
interface BookingSystem {
    fun search(city: String): String

    suspend fun book(booking: RoomBooking, key: String): String
}

/**
 * The booking system the write tool calls, kept in the same database: a booking is keyed by its idempotency key, so a
 * repeated key books nothing new.
 */
class Rooms(private val dataSource: DataSource, private val table: String = "demo_bookings") : BookingSystem {
    suspend fun createSchema() = sql {
        it.createStatement().use { statement ->
            statement.execute(
                "CREATE TABLE IF NOT EXISTS $table (idempotency_key VARCHAR(256) PRIMARY KEY, " +
                    "hotel_id VARCHAR(64) NOT NULL, nights INTEGER NOT NULL)",
            )
        }
    }

    override fun search(city: String): String = "hotel-1 in $city: 120 EUR a night; hotel-2 in $city: 95 EUR a night"

    override suspend fun book(booking: RoomBooking, key: String): String = sql { connection ->
        connection.prepareStatement(
            "INSERT INTO $table (idempotency_key, hotel_id, nights) VALUES (?, ?, ?) ON CONFLICT (idempotency_key) DO NOTHING",
        ).use { insert ->
            insert.setString(1, key)
            insert.setString(2, booking.hotelId)
            insert.setInt(3, booking.nights)
            insert.executeUpdate()
        }
        "booked ${booking.hotelId} for ${booking.nights} nights (booking $key)"
    }

    suspend fun count(): Int = sql { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT COUNT(*) FROM $table").use { row ->
                row.next()
                row.getInt(1)
            }
        }
    }

    private suspend fun <T> sql(block: (java.sql.Connection) -> T): T =
        withContext(Dispatchers.IO) { dataSource.connection.use(block) }
}

/** One read tool and one write tool that needs a person; the approver, not the requester, decides the booking. */
fun bookingAgent(model: ChatModel, store: ExecutionStore, rooms: BookingSystem): Agent<Guest> = createAgent<Guest> {
    this.model = model
    executionStore = store
    tools {
        readTool<RoomSearch>("search_rooms", "Find hotel rooms in a city") { search -> rooms.search(search.city) }
        writeTool<RoomBooking>(
            "book_room",
            "Book a hotel room from a check-in date (YYYY-MM-DD) for some nights",
            allow = { _, _ -> ToolDecision.Allow },
            // The check-in date tells two stays at one hotel apart; without it the second would replay the first.
            idempotencyKey = { booking, guest -> "booking:${guest.user}:${booking.hotelId}:${booking.checkIn}:${booking.nights}" },
            approval = requireApproval(
                principal = { _, guest -> guest.user },
                tenant = { _, _ -> "demo" },
                domainVersion = { _, _ -> "rooms@1" },
                approvers = { approval, by -> by == DEMO_APPROVER && by != approval.binding.principal },
                expiresIn = 30.minutes,
            ),
        ) { booking, _, key -> rooms.book(booking, key) }
    }
}

/**
 * A scripted model so the demo runs offline: it searches, then asks to book hotel-1, then reports the booking's result.
 * It reads only the request, so a restarted process continues where the turn paused.
 */
fun demoModel(): ChatModel = FakeModel { request ->
    val outputs = request.messages.filterIsInstance<Message.ToolOutput>()
    when (outputs.size) {
        0 -> calls(ToolCall("call_search", "search_rooms", buildJsonObject { put("city", "Lisbon") }))
        1 -> calls(
            ToolCall("call_book", "book_room", buildJsonObject { put("hotelId", "hotel-1"); put("checkIn", "2027-03-14"); put("nights", 2) }),
        )
        else -> ModelResponse(Message.Assistant("Booking result: ${outputs.last().text}"), finishReason = FinishReason.Stop)
    }
}

private fun calls(call: ToolCall): ModelResponse =
    ModelResponse(Message.Assistant("", listOf(call)), finishReason = FinishReason.ToolCalls)

/** The service: the owner's turn routes under `/turns` and the approver's under `/approvals`. */
fun Application.approvalService(agent: Agent<Guest>) {
    install(Kait) {
        // Demo only: the principal is whichever demo name the request sends, with no authentication. Never deploy this.
        principalId = { call -> demoPrincipal(call.request.headers[DEMO_USER_HEADER]) }
        // The requester sees what its paused booking asks for; without this its answers carry null arguments.
        exposeToolPayloads = true
    }
    routing {
        kaitTurns(agent, context = { call -> Guest(demoPrincipal(call.request.headers[DEMO_USER_HEADER]) ?: "nobody") })
    }
}

/**
 * The JDBC URL's data source and dialect: PostgreSQL for `jdbc:postgresql:`, SQLite otherwise. A server that stops
 * answering ends a call after 30 seconds, unless the URL sets its own `socketTimeout`. In production put a connection
 * pool in front of it: this data source opens a connection per transaction.
 */
fun databaseFor(url: String): Pair<DataSource, JdbcDialect> =
    if (url.startsWith("jdbc:postgresql:")) {
        val dataSource = PGSimpleDataSource().apply {
            socketTimeout = 30
            setURL(url)
        }
        dataSource to JdbcDialect.PostgreSql
    } else {
        SQLiteDataSource().apply { this.url = url } to JdbcDialect.Sqlite
    }

fun main() {
    // Under build/, which git ignores; the run task's working directory is this example's directory.
    val url = System.getenv("KAIT_EXAMPLE_DB_URL")?.takeIf { it.isNotBlank() } ?: "jdbc:sqlite:build/approval-ktor.db"
    val port = System.getenv("PORT")?.toIntOrNull() ?: 8080
    val (dataSource, dialect) = databaseFor(url)
    val store = JdbcExecutionStore(dataSource, dialect)
    val rooms = Rooms(dataSource)
    runBlocking {
        store.createSchema()
        rooms.createSchema()
    }
    embeddedServer(CIO, port = port) { approvalService(bookingAgent(demoModel(), store, rooms)) }.start(wait = true)
}
