@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approvalktor

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One database the service keeps its turns and bookings in; every [store] and [rooms] is a new instance over it. */
internal class ServiceDatabase(
    private val url: String,
    private val tablePrefix: String = "kait_",
    private val bookingsTable: String = "demo_bookings",
) {
    private val database = databaseFor(url)

    init {
        runBlocking {
            store().createSchema()
            rooms().createSchema()
        }
    }

    fun store(): JdbcExecutionStore = JdbcExecutionStore(database.first, database.second, tablePrefix)

    fun rooms(): Rooms = Rooms(database.first, bookingsTable)

    fun bookings(): Int = runBlocking { rooms().count() }

    /** Every table the store's own schema creates, read from that schema, so a later format's tables are dropped too. */
    fun storeTables(): List<String> =
        store().schema.mapNotNull { Regex("^CREATE TABLE IF NOT EXISTS (\\S+) ").find(it)?.groupValues?.get(1) }

    fun dropTables(vararg extra: String) {
        database.first.connection.use { connection ->
            connection.createStatement().use { statement ->
                (storeTables() + bookingsTable + extra).forEach { statement.execute("DROP TABLE IF EXISTS $it") }
            }
        }
    }
}

/** Runs the service as one process over [database], with new store, booking system and agent instances, and calls it. */
internal fun serve(database: ServiceDatabase, calls: suspend HttpClient.() -> Unit) = testApplication {
    application { approvalService(bookingAgent(demoModel(), database.store(), database.rooms())) }
    client.calls()
}

internal suspend fun HttpClient.start(runId: String): HttpResponse = post("/turns/$runId") {
    header(DEMO_USER_HEADER, DEMO_REQUESTER)
    contentType(ContentType.Application.Json)
    setBody("""{"message":"Book a room in Lisbon for two nights."}""")
}

/** The requester deciding their own booking on the owner's route. */
internal suspend fun HttpClient.decideOwn(runId: String, body: String): HttpResponse = post("/turns/$runId/decisions") {
    header(DEMO_USER_HEADER, DEMO_REQUESTER)
    contentType(ContentType.Application.Json)
    setBody(body)
}

/** [user] deciding on the approver's route, addressed by [approvalRef]. */
internal suspend fun HttpClient.decide(approvalRef: String, body: String, user: String = DEMO_APPROVER): HttpResponse =
    post("/approvals/$approvalRef/decisions") {
        header(DEMO_USER_HEADER, user)
        contentType(ContentType.Application.Json)
        setBody(body)
    }

internal suspend fun HttpClient.resume(runId: String): HttpResponse = post("/turns/$runId/resume") {
    header(DEMO_USER_HEADER, DEMO_REQUESTER)
    contentType(ContentType.Application.Json)
}

/** [user] listing on the approver's route, addressed by [approvalRef]. */
internal suspend fun HttpClient.approvals(approvalRef: String, user: String = DEMO_APPROVER): HttpResponse =
    get("/approvals/$approvalRef") { header(DEMO_USER_HEADER, user) }

internal suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

internal fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

/** The one approval a turn paused for: its id, and the reference the requester hands to the approver. */
internal class Paused(val approvalId: String, val approvalRef: String)

/** Starts turn [runId] as the requester and returns the one approval it pauses for, after checking what it asks. */
internal suspend fun HttpClient.startPaused(runId: String): Paused {
    val started = start(runId)
    assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
    val turn = started.json()
    assertEquals("awaiting_approval", turn.text("status"))
    val pending = turn.getValue("approvals").jsonArray.single().jsonObject
    assertEquals("book_room", pending.text("toolName"))
    assertEquals(buildJsonObject { put("hotelId", "hotel-1"); put("checkIn", "2027-03-14"); put("nights", 2) }, pending.getValue("arguments"))
    return Paused(pending.text("approvalId"), pending.text("approvalRef"))
}

/**
 * The README's scenario: the requester starts the turn in a first process, which pauses before the booking, and
 * stops; in a second process over the same database the requester may not approve their own booking, the approver
 * lists and approves it by its reference, and the requester resumes it: the booking is made once.
 */
internal fun pauseRestartApproveResume(database: ServiceDatabase) {
    lateinit var paused: Paused
    serve(database) { paused = startPaused("trip-1") }
    assertEquals(0, database.bookings())

    serve(database) {
        val approve = """{"approvalId":"${paused.approvalId}","decision":"approve"}"""
        assertEquals(HttpStatusCode.Forbidden, decideOwn("trip-1", approve).status)
        assertEquals(HttpStatusCode.NotFound, decide(paused.approvalRef, approve, user = DEMO_REQUESTER).status)
        val listed = approvals(paused.approvalRef).json().getValue("approvals").jsonArray
        assertEquals(paused.approvalId, listed.single().jsonObject.text("approvalId"))
        val decided = decide(paused.approvalRef, approve)
        assertEquals(HttpStatusCode.OK, decided.status, decided.bodyAsText())
        val done = resume("trip-1")
        val turn = done.json()
        assertEquals(HttpStatusCode.OK, done.status, turn.toString())
        assertEquals("completed", turn.text("status"))
        assertTrue(turn.text("text").startsWith("Booking result: booked hotel-1 for 2 nights"), turn.text("text"))
        val again = resume("trip-1")
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("run_finished", again.json().getValue("error").jsonObject.text("type"))
    }
    assertEquals(1, database.bookings())
}
