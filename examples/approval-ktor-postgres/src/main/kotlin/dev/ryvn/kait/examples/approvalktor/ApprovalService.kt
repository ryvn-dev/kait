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

/**
 * The one principal every request of this demo runs as. The service authenticates no one: a real service resolves the
 * principal from its own authentication (`principalId = { call -> call.principal<UserIdPrincipal>()?.name }` inside
 * `authenticate { }`), and that principal becomes the turn's owner and the decider.
 */
const val DEMO_PRINCIPAL: String = "demo-user"

@Serializable
data class RoomSearch(val city: String)

@Serializable
data class RoomBooking(val hotelId: String, val nights: Int)

/** Who a request runs for; built from the authenticated principal, never from the request body. */
class Guest(val user: String)

/**
 * The booking system the write tool calls, kept in the same database: a booking is keyed by its idempotency key, so a
 * repeated key books nothing new.
 */
class Rooms(private val dataSource: DataSource, private val table: String = "demo_bookings") {
    suspend fun createSchema() = sql {
        it.createStatement().use { statement ->
            statement.execute(
                "CREATE TABLE IF NOT EXISTS $table (idempotency_key VARCHAR(256) PRIMARY KEY, " +
                    "hotel_id VARCHAR(64) NOT NULL, nights INTEGER NOT NULL)",
            )
        }
    }

    fun search(city: String): String = "hotel-1 in $city: 120 EUR a night; hotel-2 in $city: 95 EUR a night"

    suspend fun book(booking: RoomBooking, key: String): String = sql { connection ->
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

/** One read tool and one write tool that needs a person; the owner confirms the booking the agent proposes. */
fun bookingAgent(model: ChatModel, store: ExecutionStore, rooms: Rooms): Agent<Guest> = createAgent<Guest> {
    this.model = model
    executionStore = store
    tools {
        readTool<RoomSearch>("search_rooms", "Find hotel rooms in a city") { search -> rooms.search(search.city) }
        writeTool<RoomBooking>(
            "book_room",
            "Book a hotel room for some nights",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, guest -> "booking:${guest.user}:${booking.hotelId}:${booking.nights}" },
            approval = requireApproval(
                principal = { _, guest -> guest.user },
                tenant = { _, _ -> "demo" },
                domainVersion = { _, _ -> "rooms@1" },
                approvers = { approval, by -> by == approval.binding.principal },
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
        1 -> calls(ToolCall("call_book", "book_room", buildJsonObject { put("hotelId", "hotel-1"); put("nights", 2) }))
        else -> ModelResponse(Message.Assistant("Booking result: ${outputs.last().text}"), finishReason = FinishReason.Stop)
    }
}

private fun calls(call: ToolCall): ModelResponse =
    ModelResponse(Message.Assistant("", listOf(call)), finishReason = FinishReason.ToolCalls)

/** The service: the turn routes under `/turns`, every request as [DEMO_PRINCIPAL]. */
fun Application.approvalService(agent: Agent<Guest>) {
    install(Kait) {
        // Demo only: a fixed principal, no authentication. Never deploy this.
        principalId = { DEMO_PRINCIPAL }
    }
    routing {
        kaitTurns(agent, context = { Guest(DEMO_PRINCIPAL) })
    }
}

/** The JDBC URL's data source and dialect: PostgreSQL for `jdbc:postgresql:`, SQLite otherwise. */
fun databaseFor(url: String): Pair<DataSource, JdbcDialect> =
    if (url.startsWith("jdbc:postgresql:")) {
        PGSimpleDataSource().apply { setURL(url) } to JdbcDialect.PostgreSql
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
