@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStoreCheckpointer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.sqlite.SQLiteDataSource
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StoresDocExampleTest {
    private val directory: File = Files.createTempDirectory("kait-stores-doc").toFile()
    private val doc = File("../docs/stores.md").readText()

    @AfterEach
    fun deleteDatabase() {
        directory.deleteRecursively()
    }

    @Test
    fun `stores doc agent example keeps history in SQLite`() = runBlocking {
        val chatModel = FakeModel.scripted("Hi there.")
        val databaseUrl = "jdbc:sqlite:${File(directory, "kait.db").path}"

        val dataSource = SQLiteDataSource().apply { url = databaseUrl }
        val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
        store.createSchema()

        val agent = createAgent {
            model = chatModel
            checkpointer = ConversationStoreCheckpointer(store)
        }
        agent.invoke("Hello", conversationId = "user-42")

        assertTrue(doc.contains("val dataSource = SQLiteDataSource().apply { url = \"jdbc:sqlite:kait.db\" }"))
        assertTrue(doc.contains("checkpointer = ConversationStoreCheckpointer(store)"))
        val stored = store.load("user-42")
        assertEquals(listOf<Message>(Message.User("Hello"), Message.Assistant("Hi there.")), stored.messages)
    }

    @Test
    fun `stores doc shows the exact schema of both dialects`() {
        val dataSource = SQLiteDataSource()
        val documented = Regex("```sql\n(.*?)\n```", RegexOption.DOT_MATCHES_ALL).findAll(doc).map { it.groupValues[1] }.toList()

        assertEquals(
            listOf(
                JdbcConversationStore(dataSource, JdbcDialect.Sqlite).schema,
                JdbcConversationStore(dataSource, JdbcDialect.PostgreSql).schema,
            ),
            documented,
        )
    }
}
