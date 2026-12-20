@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.CheckpointVersioning
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Usage
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class EvictionGate(val note: String = "")

/** A wrapper written by hand: it forwards every member to the checkpointer it wraps. */
private class HandWrittenWrapper(private val inner: Checkpointer) : Checkpointer {
    override val versioning: CheckpointVersioning get() = inner.versioning

    override suspend fun load(conversationId: String): List<Message> = inner.load(conversationId)

    override suspend fun save(conversationId: String, messages: List<Message>) = inner.save(conversationId, messages)
}

/** A checkpointer that cannot compare-and-set and says so. */
private class MapCheckpointer : Checkpointer {
    private val saved = ConcurrentHashMap<String, List<Message>>()

    override val versioning: CheckpointVersioning = CheckpointVersioning.LastWriterWins

    override suspend fun load(conversationId: String): List<Message> = saved[conversationId].orEmpty()

    override suspend fun save(conversationId: String, messages: List<Message>) {
        saved[conversationId] = messages
    }
}

/** A wrapper that delegates the whole interface. */
private class DelegatingWrapper(inner: Checkpointer) : Checkpointer by inner

/** Two agents sharing one checkpointer run a turn each on one conversation, both from the version they loaded. */
class CheckpointerContractTest {
    private suspend fun twoTurnsFromOneVersion(checkpointer: Checkpointer): Pair<List<Result<AgentResult>>, List<Message>> {
        val arrived = AtomicInteger()
        val bothLoaded = CompletableDeferred<Unit>()
        val model = FakeModel { request ->
            if (arrived.incrementAndGet() == 2) bothLoaded.complete(Unit)
            bothLoaded.await()
            val asked = (request.messages.last() as Message.User).text
            ModelResponse(Message.Assistant("answer to $asked"), Usage(1, 1), FinishReason.Stop)
        }
        val first = createAgent { this.model = model; this.checkpointer = checkpointer; maxRetries = 0 }
        val second = createAgent { this.model = model; this.checkpointer = checkpointer; maxRetries = 0 }
        val results = coroutineScope {
            val a = async { runCatching { first.invoke("turn A", "thread-1") } }
            val b = async { runCatching { second.invoke("turn B", "thread-1") } }
            listOf(a.await(), b.await())
        }
        return results to checkpointer.load("thread-1")
    }

    private suspend fun assertStaleSaveConflicts(checkpointer: Checkpointer) {
        val (results, history) = twoTurnsFromOneVersion(checkpointer)
        val failures = results.mapNotNull { it.exceptionOrNull() }
        assertEquals(1, failures.size, "exactly one turn loses; failures: $failures")
        val conflict = assertIs<ConversationVersionConflictException>(failures.single())
        assertEquals("KAIT-E124", conflict.code)
        val winner = results.single { it.isSuccess }.getOrThrow()
        assertEquals(winner.messages, history, "the winner's turn is stored intact and the loser's is not")
        assertEquals(2, history.size)
    }

    private suspend fun assertStaleRunConflictsAfterEviction(checkpointer: Checkpointer) = coroutineScope {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val slow = createAgent {
            model = FakeModel.ofSteps(FakeStep.reply("a1"), FakeStep.toolCall("wait"), FakeStep.reply("a2"))
            this.checkpointer = checkpointer
            maxRetries = 0
            tools {
                readTool<EvictionGate>("wait", "Waits for the gate") {
                    entered.complete(Unit)
                    gate.await()
                    "opened"
                }
            }
        }
        val other = createAgent { model = FakeModel.scripted("z1", "a-again"); this.checkpointer = checkpointer; maxRetries = 0 }
        slow.invoke("first turn", "a")
        val pending = async { runCatching { slow.invoke("stale turn", "a") } }
        entered.await()
        other.invoke("evicts a", "z")
        val recreated = other.invoke("creates a again", "a")
        gate.complete(Unit)

        val conflict = assertIs<ConversationVersionConflictException>(pending.await().exceptionOrNull())
        assertEquals("KAIT-E124", conflict.code)
        assertEquals(recreated.messages, checkpointer.load("a"), "the stale run overwrote the conversation created again")
    }

    @Test
    fun `in-memory checkpointer - a stale save conflicts`() = runTest {
        assertStaleSaveConflicts(InMemoryCheckpointer())
    }

    @Test
    fun `in-memory checkpointer behind a delegating wrapper - a stale save still conflicts`() = runTest {
        assertStaleSaveConflicts(DelegatingWrapper(InMemoryCheckpointer()))
    }

    @Test
    fun `in-memory checkpointer behind a hand-written wrapper - a stale save still conflicts`() = runTest {
        assertStaleSaveConflicts(HandWrittenWrapper(InMemoryCheckpointer()))
    }

    @Test
    fun `conversation-store checkpointer - a stale save conflicts`() = runTest {
        assertStaleSaveConflicts(ConversationStoreCheckpointer(InMemoryConversationStore()))
    }

    @Test
    fun `conversation-store checkpointer behind a delegating wrapper - a stale save still conflicts`() = runTest {
        assertStaleSaveConflicts(DelegatingWrapper(ConversationStoreCheckpointer(InMemoryConversationStore())))
    }

    @Test
    fun `conversation-store checkpointer behind a hand-written wrapper - a stale save still conflicts`() = runTest {
        assertStaleSaveConflicts(HandWrittenWrapper(ConversationStoreCheckpointer(InMemoryConversationStore())))
    }

    @Test
    fun `a checkpointer that declares last-writer-wins loses the earlier of two concurrent turns`() = runTest {
        val (results, history) = twoTurnsFromOneVersion(MapCheckpointer())
        assertTrue(results.all { it.isSuccess }, "neither save is refused: $results")
        val turns = results.map { it.getOrThrow().messages }
        assertTrue(history in turns, "the stored history is one whole turn")
        assertEquals(2, history.size, "the other turn is lost, not merged")
    }

    @Test
    fun `in-memory checkpointer - a stale run conflicts after its conversation was evicted and created again`() = runTest {
        assertStaleRunConflictsAfterEviction(InMemoryCheckpointer(maxConversations = 1))
    }

    @Test
    fun `conversation-store checkpointer - a stale run conflicts after its conversation was evicted and created again`() = runTest {
        assertStaleRunConflictsAfterEviction(ConversationStoreCheckpointer(InMemoryConversationStore(maxConversations = 1)))
    }

    @Test
    fun `conversation-store checkpointer - a stale direct writer conflicts after its conversation was evicted and created again`() = runTest {
        val store = InMemoryConversationStore(maxConversations = 1)
        val checkpointer = ConversationStoreCheckpointer(store)
        checkpointer.save("a", listOf(Message.User("first")))
        val history = checkpointer.load("a")
        store.save("z", listOf(Message.User("evicts a")), VersionedConversation.NO_VERSION)
        val recreated = store.save("a", listOf(Message.User("created again")), VersionedConversation.NO_VERSION)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            checkpointer.save("a", history + Message.User("stale write"))
        }

        assertEquals(recreated, conflict.actualVersion)
        assertEquals(listOf<Message>(Message.User("created again")), checkpointer.load("a"))
    }
}
