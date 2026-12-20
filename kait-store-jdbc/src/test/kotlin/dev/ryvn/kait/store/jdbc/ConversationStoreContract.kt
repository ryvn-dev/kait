@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.VersionedConversation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

abstract class ConversationStoreContract {

    protected abstract fun createStore(): ConversationStore

    protected open fun disposeStore() {}

    /** Makes [store] lose [conversationId] the way this kind of store can: eviction, or a row deleted with SQL. */
    protected abstract suspend fun forget(store: ConversationStore, conversationId: String)

    private lateinit var store: ConversationStore

    @BeforeEach
    fun openStore() {
        store = createStore()
    }

    @AfterEach
    fun closeStore() {
        disposeStore()
    }

    @Test
    fun `load of an unknown conversation returns no messages at no version`() = runTest {
        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("unknown"))
    }

    @Test
    fun `save then load round-trips every message kind including tool calls and results`() = runTest {
        val messages = everyMessageKind()

        val version = store.save("c1", messages, VersionedConversation.NO_VERSION)

        assertEquals(VersionedConversation(messages, version), store.load("c1"))
    }

    @Test
    fun `each save returns a greater version that load reports`() = runTest {
        val first = store.save("c1", listOf(Message.User("one")), VersionedConversation.NO_VERSION)
        val second = store.save("c1", listOf(Message.User("one"), Message.User("two")), first)

        assertTrue(first > VersionedConversation.NO_VERSION)
        assertTrue(second > first)
        assertEquals(VersionedConversation(listOf(Message.User("one"), Message.User("two")), second), store.load("c1"))
    }

    @Test
    fun `stale expected version conflicts and leaves the stored conversation unchanged`() = runTest {
        val first = store.save("c1", listOf(Message.User("one")), VersionedConversation.NO_VERSION)
        val second = store.save("c1", listOf(Message.User("two")), first)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("c1", listOf(Message.User("stale write")), first)
        }

        assertEquals("c1", conflict.conversationId)
        assertEquals(first, conflict.expectedVersion)
        assertEquals(second, conflict.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("two")), second), store.load("c1"))
    }

    @Test
    fun `creating a conversation that already exists conflicts`() = runTest {
        val version = store.save("c1", listOf(Message.User("first")), VersionedConversation.NO_VERSION)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("c1", listOf(Message.User("second creator")), VersionedConversation.NO_VERSION)
        }

        assertEquals(version, conflict.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("first")), version), store.load("c1"))
    }

    @Test
    fun `expected version that the store never reached conflicts`() = runTest {
        val absent = assertFailsWith<ConversationVersionConflictException> {
            store.save("never-saved", listOf(Message.User("x")), 3)
        }
        val version = store.save("c1", listOf(Message.User("one")), VersionedConversation.NO_VERSION)
        val ahead = assertFailsWith<ConversationVersionConflictException> {
            store.save("c1", listOf(Message.User("x")), version + 5)
        }

        assertEquals(VersionedConversation.NO_VERSION, absent.actualVersion)
        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("never-saved"))
        assertEquals(version, ahead.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("one")), version), store.load("c1"))
    }

    @Test
    open fun `a stale writer conflicts after its conversation was lost and created again`() = runTest {
        val stale = store.save("c1", listOf(Message.User("first")), VersionedConversation.NO_VERSION)
        forget(store, "c1")
        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("c1"))
        val recreated = store.save("c1", listOf(Message.User("recreated")), VersionedConversation.NO_VERSION)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("c1", listOf(Message.User("stale write")), stale)
        }

        assertEquals(stale, conflict.expectedVersion)
        assertEquals(recreated, conflict.actualVersion)
        assertEquals(VersionedConversation(listOf(Message.User("recreated")), recreated), store.load("c1"))
    }

    @Test
    fun `concurrent savers on one version have exactly one winner and the rest conflict`() = runTest {
        val base = store.save("c1", listOf(Message.User("base")), VersionedConversation.NO_VERSION)

        assertExactlyOneWinner(race("c1", base), base)
    }

    @Test
    fun `concurrent creators of one new conversation have exactly one winner`() = runTest {
        assertExactlyOneWinner(race("c1", VersionedConversation.NO_VERSION), VersionedConversation.NO_VERSION)
    }

    @Test
    fun `conversations are isolated from each other`() = runTest {
        val a = store.save("a", listOf(Message.User("for a")), VersionedConversation.NO_VERSION)
        val b = store.save("b", listOf(Message.User("for b")), VersionedConversation.NO_VERSION)
        store.save("a", listOf(Message.User("for a"), Message.Assistant("a only")), a)

        assertEquals(VersionedConversation(listOf(Message.User("for b")), b), store.load("b"))
        assertEquals(listOf(Message.User("for a"), Message.Assistant("a only")), store.load("a").messages)
        val conflict = assertFailsWith<ConversationVersionConflictException> {
            store.save("b", listOf(Message.User("x")), b + 1)
        }
        assertEquals("b", conflict.conversationId)
    }

    @Test
    fun `large history round-trips intact`() = runTest {
        val filler = "x".repeat(500)
        val messages = (1..LARGE_HISTORY).map { i ->
            if (i % 2 == 0) Message.Assistant("answer $i $filler") else Message.User("question $i $filler")
        }

        val version = store.save("long", messages, VersionedConversation.NO_VERSION)
        val loaded = store.load("long")

        assertEquals(version, loaded.version)
        assertEquals(LARGE_HISTORY, loaded.messages.size)
        assertEquals(messages, loaded.messages)
    }

    @Test
    fun `negative expected version is rejected without touching the store`() = runTest {
        assertFailsWith<IllegalArgumentException> { store.save("c1", listOf(Message.User("x")), -1) }

        assertEquals(VersionedConversation(emptyList(), VersionedConversation.NO_VERSION), store.load("c1"))
    }

    private suspend fun race(conversationId: String, expectedVersion: Long): List<Pair<String, Result<Long>>> =
        withContext(Dispatchers.Default) {
            val start = CompletableDeferred<Unit>()
            val savers = (1..SAVERS).map { writer ->
                async {
                    start.await()
                    val text = "writer $writer"
                    text to runCatching { store.save(conversationId, listOf(Message.User(text)), expectedVersion) }
                }
            }
            start.complete(Unit)
            savers.awaitAll()
        }

    private suspend fun assertExactlyOneWinner(outcomes: List<Pair<String, Result<Long>>>, expectedVersion: Long) {
        val winners = outcomes.filter { it.second.isSuccess }
        assertEquals(1, winners.size, "expected exactly one winner, got ${winners.map { it.first }}")
        val (winnerText, winnerResult) = winners.single()
        val winnerVersion = winnerResult.getOrThrow()
        outcomes.filter { it.second.isFailure }.forEach { (_, result) ->
            val conflict = assertIs<ConversationVersionConflictException>(result.exceptionOrNull())
            assertEquals(expectedVersion, conflict.expectedVersion)
            assertEquals(winnerVersion, conflict.actualVersion)
        }
        assertEquals(VersionedConversation(listOf(Message.User(winnerText)), winnerVersion), store.load("c1"))
    }

    private fun everyMessageKind(): List<Message> = listOf(
        Message.System("You are terse."),
        Message.User("Book a table for 2 tonight, 今晚七點, \"quoted\" \\ backslash\nnew line"),
        Message.Assistant(
            "Checking.",
            listOf(
                ToolCall(
                    "call_1",
                    "find_table",
                    buildJsonObject {
                        put("party", 2)
                        put("time", "19:00")
                        put("budget", 12.5)
                        putJsonObject("filters") {
                            put("outdoor", false)
                            putJsonArray("areas") {
                                add("garden")
                                add(JsonNull)
                            }
                        }
                    },
                ),
                ToolCall("call_2", "broken_tool", JsonObject(emptyMap()), argumentsError = "Unexpected end of JSON input"),
            ),
        ),
        Message.ToolOutput("call_1", "{\"table\":7}"),
        Message.ToolOutput("call_2", "Arguments could not be parsed.", isError = true),
        Message.Assistant("Table 7 is yours."),
    )

    private companion object {
        const val SAVERS = 8
        const val LARGE_HISTORY = 2_000
    }
}
