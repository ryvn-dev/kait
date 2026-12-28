@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.encrypt

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.store.jdbc.StoredContentCodec
import dev.ryvn.kait.store.jdbc.StoredPlace
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

// region codec
/** AES-GCM with [keys] by their id. New content is encrypted with the key [current], or stored as it is when that is null. */
class AesGcmCodec(private val keys: Map<Byte, SecretKey>, private val current: Byte?) : StoredContentCodec {
    private val random = SecureRandom()

    override val name = "aes-gcm"

    // The id of the key, a new nonce, and the ciphertext with its tag.
    override fun encode(content: ByteArray, place: StoredPlace): ByteArray? {
        val keyId = current ?: return null
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        return byteArrayOf(keyId) + nonce + cipher(Cipher.ENCRYPT_MODE, keyId, nonce, place).doFinal(content)
    }

    override fun decode(encoded: ByteArray, place: StoredPlace): ByteArray {
        require(encoded.size > NONCE_BYTES) { "The encrypted content is cut off." }
        val nonce = encoded.copyOfRange(1, 1 + NONCE_BYTES)
        val ciphertext = encoded.copyOfRange(1 + NONCE_BYTES, encoded.size)
        return cipher(Cipher.DECRYPT_MODE, encoded[0], nonce, place).doFinal(ciphertext)
    }

    private fun cipher(mode: Int, keyId: Byte, nonce: ByteArray, place: StoredPlace): Cipher {
        val key = requireNotNull(keys[keyId]) { "There is no key with id $keyId." }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(TAG_BITS, nonce))
            updateAAD(place.id.toByteArray()) // content moved to another row does not decrypt
        }
    }

    private companion object {
        const val NONCE_BYTES = 12
        const val TAG_BITS = 128
    }
}
// endregion

@Serializable
class Refund(val order: String, val reason: String)

fun refundAgent(chatModel: ChatModel, dataSource: DataSource, key: SecretKey): SimpleAgent {
    // region stores
    val codec = AesGcmCodec(keys = mapOf(1.toByte() to key), current = 1)
    val executions = JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, codec = codec)
    val conversations = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = codec)
    // endregion
    return refundAgent(chatModel, executions, conversations)
}

fun refundAgent(chatModel: ChatModel, executions: JdbcExecutionStore, conversations: JdbcConversationStore): SimpleAgent = createAgent {
    model = chatModel
    executionStore = executions
    checkpointer = ConversationStoreCheckpointer(conversations)
    tools {
        writeTool<Refund>(
            "refund", "Refund an order",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { refund, _ -> "refund:${refund.order}" },
            approval = requireApproval(
                principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "1" },
                approvers = { _, by -> by == "manager" }, expiresIn = 1.hours,
            ),
        ) { refund, _, _ -> "Refunded ${refund.order}: ${refund.reason}" }
    }
}

fun beforeEveryProcessHasIt(key: SecretKey): StoredContentCodec =
    // region first
    AesGcmCodec(keys = mapOf(1.toByte() to key), current = null)
    // endregion

fun afterTheKeyChanged(oldKey: SecretKey, newKey: SecretKey): StoredContentCodec =
    // region new-key
    AesGcmCodec(keys = mapOf(1.toByte() to oldKey, 2.toByte() to newKey), current = 2)
    // endregion

class EncryptStoredTextGuideTest {
    @TempDir
    lateinit var directory: Path

    private val dataSource by lazy { SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" } }
    private val alice = TurnOwner("alice", "acme")
    private val key = newKey()

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun model() = FakeModel.byRound(
        FakeStep.toolCall("refund", """{"order":"A-1","reason":"arrived broken"}"""),
        FakeStep.reply("You get your money back."),
    )

    private suspend fun createTables() {
        JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).createSchema()
        JdbcConversationStore(dataSource, JdbcDialect.Sqlite).createSchema()
    }

    private fun column(sql: String): List<String> = dataSource.connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { row -> buildList { while (row.next()) add(row.getString(1)) } }
        }
    }

    private fun approve(turn: Turn) = ApprovalDecision.approve(assertIs<Turn.AwaitingApproval>(turn).approvals.single().approvalId, by = "manager")

    @Test
    fun `a turn that waits for a person is stored encrypted and goes on with the key`(): Unit = runBlocking {
        createTables()

        val asked = refundAgent(model(), dataSource, key).start("My order A-1 is broken", "run-1", "chat-1", alice)

        val state = column("SELECT payload FROM kait_runs").single()
        assertTrue(state.startsWith("kait-codec:aes-gcm:"), state)
        val done = refundAgent(model(), dataSource, key).resume("run-1", alice, approve(asked))
        assertEquals("You get your money back.", assertIs<Turn.Completed>(done).result.text)
        val stored = column("SELECT payload FROM kait_runs") + column("SELECT payload FROM kait_steps") +
            column("SELECT payload FROM kait_approvals") + column("SELECT payload FROM kait_conversations")
        assertTrue(stored.all { it.startsWith("kait-codec:aes-gcm:") }, "$stored")
        assertFalse(stored.any { "broken" in it })
        assertEquals(listOf("refund:A-1"), column("SELECT idempotency_key FROM kait_steps WHERE tool = 'refund'"), "the key stays readable")
    }

    @Test
    fun `with no current key the codec encrypts nothing and reads what is encrypted`(): Unit = runBlocking {
        createTables()
        fun store(codec: StoredContentCodec?) = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = codec)
        val first = store(beforeEveryProcessHasIt(key))
        first.save("plain", listOf(Message.User("hello")), 0)
        assertEquals(listOf<Message>(Message.User("hello")), store(null).load("plain").messages)

        store(AesGcmCodec(mapOf(1.toByte() to key), current = 1)).save("sealed", listOf(Message.User("hello")), 0)
        assertEquals(listOf<Message>(Message.User("hello")), first.load("sealed").messages)
    }

    @Test
    fun `after a new key the old one still reads, and without it nothing is returned`(): Unit = runBlocking {
        createTables()
        val asked = refundAgent(model(), dataSource, key).start("My order A-1 is broken", "run-1", "chat-1", alice)
        val newKey = newKey()

        fun agent(codec: StoredContentCodec) = refundAgent(
            model(), JdbcExecutionStore(dataSource, JdbcDialect.Sqlite, codec = codec), JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = codec),
        )
        val onlyNew = AesGcmCodec(mapOf(2.toByte() to newKey), current = 2)
        val refused = assertFailsWith<KaitConfigurationException> { agent(onlyNew).resume("run-1", alice, approve(asked)) }
        assertEquals("KAIT-E259", refused.code)
        val wrong = AesGcmCodec(mapOf(1.toByte() to newKey), current = 1)
        assertIs<AEADBadTagException>(assertFailsWith<KaitConfigurationException> { agent(wrong).resume("run-1", alice, approve(asked)) }.cause)

        assertIs<Turn.Completed>(agent(afterTheKeyChanged(key, newKey)).resume("run-1", alice, approve(asked)))
        val messages = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = onlyNew).load("chat-1").messages
        assertContains(messages, Message.User("My order A-1 is broken"), "the conversation was written with the new key")
    }

    @Test
    fun `content moved to another row does not decrypt`(): Unit = runBlocking {
        createTables()
        val conversations = JdbcConversationStore(dataSource, JdbcDialect.Sqlite, codec = AesGcmCodec(mapOf(1.toByte() to key), current = 1))
        for (id in listOf("alice", "bob")) conversations.save(id, listOf(Message.User("I am $id")), 0)

        dataSource.connection.use { connection ->
            connection.createStatement().use {
                it.executeUpdate("UPDATE kait_conversations SET payload = (SELECT payload FROM kait_conversations WHERE conversation_id = 'bob') WHERE conversation_id = 'alice'")
            }
        }

        assertEquals("KAIT-E259", assertFailsWith<KaitConfigurationException> { conversations.load("alice") }.code)
        assertEquals(listOf<Message>(Message.User("I am bob")), conversations.load("bob").messages)
    }
}
