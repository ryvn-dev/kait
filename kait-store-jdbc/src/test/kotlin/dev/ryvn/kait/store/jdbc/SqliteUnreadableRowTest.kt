@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ApprovalBinding
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A stored row this version cannot read is KAIT-E217 with its table and id, and without the text of its payload. */
@Tag(ALSO_WITH_CODEC)
class SqliteUnreadableRowTest {
    private val directory: File = Files.createTempDirectory("kait-sqlite-unreadable").toFile()
    private val source = SQLiteDataSource().apply { url = "jdbc:sqlite:${File(directory, "store.db").path}" }

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `a conversation row that is no JSON or not a history names its table and id and quotes nothing`() = runTest {
        val store = JdbcConversationStore(source, JdbcDialect.Sqlite)
        store.createSchema()
        store.save("c1", listOf(Message.User("hello")), VersionedConversation.NO_VERSION)

        for (payload in listOf("private words", """{"format":1,"messages":[{"type":"private words"}]}""", """["private words"]""")) {
            execute("UPDATE kait_conversations SET payload = '$payload' WHERE conversation_id = 'c1'")
            val failure = assertFailsWith<KaitConfigurationException>(payload) { store.load("c1") }
            assertUnreadable(failure, "conversation 'c1'", "kait_conversations")
        }
    }

    @Test
    fun `a run, an approval and its decision time that cannot be read name their table and id and quote nothing`() = runTest {
        val store = JdbcExecutionStore(source, JdbcDialect.Sqlite)
        store.createSchema()
        val version = store.saveRun("r1", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        val binding = ApprovalBinding("r1", StepKey("book", 2), "create_booking", "sha256:00", "alice", "acme", "quote@1")
        store.requestApproval("r1", "ap-1", binding, java.time.Instant.now().plusSeconds(600), version)

        execute("UPDATE kait_approvals SET decided_at = 'private words' WHERE approval_id = 'ap-1'")
        assertUnreadable(assertFailsWith { store.loadApproval("r1", "ap-1") }, "approval 'ap-1' of run 'r1'", "kait_approvals")
        execute("UPDATE kait_approvals SET decided_at = NULL, payload = '{\"private words' WHERE approval_id = 'ap-1'")
        assertUnreadable(assertFailsWith { store.loadApproval("r1", "ap-1") }, "approval 'ap-1' of run 'r1'", "kait_approvals")
        store.saveRun("r2", RunStatus.Running, JsonPrimitive("state"), RunSnapshot.NO_VERSION)
        execute("UPDATE kait_runs SET payload = 'private words' WHERE run_id = 'r2'")
        assertUnreadable(assertFailsWith { store.loadRun("r2") }, "run 'r2'", "kait_runs")
    }

    private fun assertUnreadable(failure: KaitConfigurationException, what: String, table: String) {
        assertEquals("KAIT-E217", failure.code)
        assertTrue("$what in table $table " in failure.message!!, failure.message)
        assertFalse("private words" in failure.message!!, failure.message)
        assertNull(failure.cause)
    }

    private fun execute(sql: String) {
        source.connection.use { connection -> connection.createStatement().use { it.executeUpdate(sql) } }
    }
}
