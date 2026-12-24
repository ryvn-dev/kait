@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approvalktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.decideAsApprover
import dev.ryvn.kait.ktor.turnOwnerFor
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.verifyWrites
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.postgresql.ds.PGSimpleDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The service over a SQLite file, offline, with the scripted model. */
class ApprovalServiceTest {
    private val directory: File = Files.createTempDirectory("kait-approval-ktor").toFile()
    private val database = ServiceDatabase("jdbc:sqlite:${File(directory, "service.db").path}")

    @AfterTest
    fun removeDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `a turn paused in one process is approved and resumed in another, and books once`() {
        pauseRestartApproveResume(database)
    }

    @Test
    fun `a PostgreSQL call is bounded by a socket timeout the URL can set`() {
        fun socketTimeoutOf(url: String): Int = (databaseFor(url).first as PGSimpleDataSource).socketTimeout

        assertEquals(30, socketTimeoutOf("jdbc:postgresql://localhost:5432/kait"))
        assertEquals(5, socketTimeoutOf("jdbc:postgresql://localhost:5432/kait?socketTimeout=5"))
    }

    @Test
    fun `a request without one of the demo principals is refused`() {
        serve(database) {
            val anonymous = post("/turns/trip-4") {
                contentType(ContentType.Application.Json)
                setBody("""{"message":"Book a room in Lisbon for two nights."}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, anonymous.status)
        }
    }

    @Test
    fun `a rejection books nothing and its message reaches the model`() {
        serve(database) {
            val paused = startPaused("trip-2")
            val rejected = decide(
                paused.approvalRef, """{"approvalId":"${paused.approvalId}","decision":"reject","message":"Too expensive, try hotel-2"}""",
            )
            assertEquals(HttpStatusCode.OK, rejected.status)
            val turn = resume("trip-2").json()
            assertEquals("completed", turn.text("status"))
            assertTrue("Too expensive, try hotel-2" in turn.text("text"), turn.text("text"))
        }
        assertEquals(0, database.bookings())
    }

    @Test
    fun `a resume before the decision answers the same pending approval and books nothing`() {
        serve(database) {
            val paused = startPaused("trip-3")
            val turn = resume("trip-3").json()
            assertEquals("awaiting_approval", turn.text("status"))
            assertEquals(paused.approvalId, turn.getValue("approvals").jsonArray.single().jsonObject.text("approvalId"))
        }
        assertEquals(0, database.bookings())
    }

    @Test
    fun `no stop, lost reply or retry books a room twice`() = runTest {
        verifyWrites(createStore = { clock -> InMemoryExecutionStore(clock = clock) }, app = { searchedAgent() }) {
            call("start") { requesterAsks(it) }
            call("approve") { agent ->
                val asked = agent.pendingApprovals("trip-1", turnOwnerFor(DEMO_REQUESTER))
                asked.forEach { agent.decideAsApprover("trip-1", ApprovalDecision.approve(it.approvalId, DEMO_APPROVER)) }
            }
            call("resume") { requesterAsks(it) }
            invariant("one request books at most one room") { assertTrue(system.effects.size <= 1, "booked ${system.effects.size} times") }
        }
    }

    /** What the requester's two routes do: start the turn, or resume the one that is there. */
    private suspend fun CrashTest.Process.requesterAsks(agent: Agent<Guest>): Turn {
        val owner = turnOwnerFor(DEMO_REQUESTER)
        if (store.loadRun("trip-1") != null) return agent.resume("trip-1", Guest(DEMO_REQUESTER), owner)
        return agent.start("Book a room in Lisbon for two nights.", Guest(DEMO_REQUESTER), "trip-1", owner = owner)
    }

    /** The example's agent on the store of the search, with `system` in place of the booking system. */
    private fun CrashTest.Process.searchedAgent(): Agent<Guest> = bookingAgent(
        demoModel(), store,
        object : BookingSystem {
            override fun search(city: String) = "hotel-1 in $city"

            override suspend fun book(booking: RoomBooking, key: String) = system.act(key, answer = "booked ${booking.hotelId}")
        },
    )
}
