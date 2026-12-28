@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc.undertest

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.store.jdbc.JdbcDialect
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** That testWithCodec tests what it says: without this, a lost property would run every test a second time without a codec. */
@Tag(ALSO_WITH_CODEC)
class StoresUnderTestTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `the stores of the tests write through a codec in testWithCodec, and as before in test`(): Unit = runBlocking {
        val source = SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" }
        val executions = JdbcExecutionStore(source, JdbcDialect.Sqlite).also { it.createSchema() }
        val conversations = JdbcConversationStore(source, JdbcDialect.Sqlite).also { it.createSchema() }
        executions.saveRun("r1", RunStatus.Running, JsonNull, RunSnapshot.NO_VERSION)
        conversations.save("c1", listOf(Message.User("hello")), VersionedConversation.NO_VERSION)

        val start = if (System.getProperty(CODEC_PROPERTY) == "true") "kait-codec:scrambled:" else "{"
        for (table in listOf("kait_runs", "kait_conversations")) {
            val stored = source.connection.use { connection ->
                connection.createStatement().use { statement -> statement.executeQuery("SELECT payload FROM $table").use { it.getString(1) } }
            }
            assertTrue(stored.startsWith(start), "$table holds $stored")
        }
        assertEquals(listOf<Message>(Message.User("hello")), conversations.load("c1").messages)
    }
}
