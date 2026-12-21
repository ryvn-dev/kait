package dev.ryvn.kait.examples.approvalktor

import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * The README's scenario against the PostgreSQL database named by KAIT_TEST_POSTGRES_URL. The build excludes this class
 * when the variable is not set, so it is never reported as skipped; run directly without it, it fails.
 */
class PostgresApprovalServiceTest {
    private val url: String = System.getenv("KAIT_TEST_POSTGRES_URL")?.takeIf { it.isNotBlank() }
        ?: error("KAIT_TEST_POSTGRES_URL is not set: this test needs a PostgreSQL database; the build excludes it without one.")
    private val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
    private val database = ServiceDatabase(url, tablePrefix = "kait_ex_${suffix}_", bookingsTable = "demo_bookings_$suffix")

    @AfterTest
    fun dropTables() {
        database.dropTables()
    }

    @Test
    fun `a turn paused in one process is approved and resumed in another over PostgreSQL, and books once`() {
        pauseRestartApproveResume(database)
    }
}
