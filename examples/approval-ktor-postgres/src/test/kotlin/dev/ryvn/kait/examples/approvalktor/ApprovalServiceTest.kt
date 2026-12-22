@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approvalktor

import dev.ryvn.kait.ExperimentalKaitApi
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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
}
