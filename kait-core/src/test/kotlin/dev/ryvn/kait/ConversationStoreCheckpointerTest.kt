@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
data class GateInput(val note: String = "")

class ConversationStoreCheckpointerTest {

    @Test
    fun `agent keeps history through a conversation store and advances its version`() = runTest {
        val store = InMemoryConversationStore()
        val agent = createAgent {
            model = FakeModel { request ->
                val users = request.messages.filterIsInstance<Message.User>().joinToString("|") { it.text }
                ModelResponse(Message.Assistant("saw $users"), Usage(1, 1), FinishReason.Stop)
            }
            checkpointer = ConversationStoreCheckpointer(store)
        }

        agent.invoke("one", conversationId = "c1")
        val afterFirst = store.load("c1").version
        val second = agent.invoke("two", conversationId = "c1")

        assertEquals("saw one|two", second.text)
        val stored = store.load("c1")
        assertTrue(afterFirst > VersionedConversation.NO_VERSION)
        assertTrue(stored.version > afterFirst)
        assertEquals(listOf("one", "two"), stored.messages.filterIsInstance<Message.User>().map { it.text })
    }

    @Test
    fun `run that loses the version race to another agent fails with a conflict and is not re-run`() = runTest {
        val store = InMemoryConversationStore()
        assertLoserConflicts(store, ConversationStoreCheckpointer(store), ConversationStoreCheckpointer(store))
    }

    @Test
    fun `two agents sharing one checkpointer still conflict because versions are tracked per run`() = runTest {
        val store = InMemoryConversationStore()
        val shared = ConversationStoreCheckpointer(store)
        assertLoserConflicts(store, shared, shared)
    }

    @Test
    fun `save outside a run conflicts after another writer saved since the load`() = runTest {
        val store = InMemoryConversationStore()
        val checkpointer = ConversationStoreCheckpointer(store)
        checkpointer.save("c1", listOf(Message.User("first")))
        checkpointer.load("c1")
        store.save("c1", listOf(Message.User("other writer")), store.load("c1").version)

        val conflict = assertFailsWith<ConversationVersionConflictException> {
            checkpointer.save("c1", listOf(Message.User("stale")))
        }

        assertEquals(1, conflict.expectedVersion)
        assertEquals(2, conflict.actualVersion)
        assertEquals(listOf<Message>(Message.User("other writer")), store.load("c1").messages)
    }

    @Test
    fun `save without a load expects no stored conversation and never overwrites one`() = runTest {
        val store = InMemoryConversationStore()
        store.save("existing", listOf(Message.User("kept")), VersionedConversation.NO_VERSION)
        val checkpointer = ConversationStoreCheckpointer(store)

        checkpointer.save("new", listOf(Message.User("created")))
        assertFailsWith<ConversationVersionConflictException> {
            checkpointer.save("existing", listOf(Message.User("blind write")))
        }

        assertEquals(listOf<Message>(Message.User("created")), store.load("new").messages)
        assertEquals(listOf<Message>(Message.User("kept")), store.load("existing").messages)
    }

    @Test
    fun `a direct writer saves again against the version its own last save returned`() = runTest {
        val store = InMemoryConversationStore()
        val checkpointer = ConversationStoreCheckpointer(store)
        val history = checkpointer.load("c1")

        checkpointer.save("c1", history + Message.User("one"))
        checkpointer.save("c1", history + Message.User("one") + Message.User("two"))

        assertEquals(listOf<Message>(Message.User("one"), Message.User("two")), store.load("c1").messages)
    }

    @Test
    fun `a direct save from another coroutine than the load is a new writer and never overwrites`() = runTest {
        val store = InMemoryConversationStore()
        val checkpointer = ConversationStoreCheckpointer(store)
        checkpointer.save("c1", listOf(Message.User("start")))
        val history = checkpointer.load("c1")

        val conflict = async {
            runCatching { checkpointer.save("c1", history + Message.User("elsewhere")) }.exceptionOrNull()
        }.await()

        assertIs<ConversationVersionConflictException>(conflict)
        assertEquals(VersionedConversation.NO_VERSION, conflict.expectedVersion)
        val explicit = store.load("c1")
        store.save("c1", explicit.messages + Message.User("with the version held"), explicit.version)
        assertEquals(
            listOf<Message>(Message.User("start"), Message.User("with the version held")),
            store.load("c1").messages,
        )
    }

    private suspend fun TestScope.assertLoserConflicts(
        store: InMemoryConversationStore,
        slowCheckpointer: Checkpointer,
        fastCheckpointer: Checkpointer,
    ) {
        val toolStarted = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val toolRuns = AtomicInteger(0)
        val slowModel = FakeModel.ofSteps(FakeStep.toolCall("wait_for_gate"), FakeStep.reply("slow answer"))
        val slow = createAgent {
            model = slowModel
            checkpointer = slowCheckpointer
            tools {
                readTool<GateInput>("wait_for_gate", "Waits until the test opens the gate") {
                    toolRuns.incrementAndGet()
                    toolStarted.complete(Unit)
                    gate.await()
                    "opened"
                }
            }
        }
        val fast = createAgent {
            model = FakeModel.scripted("fast answer")
            checkpointer = fastCheckpointer
        }

        val slowRun = async { runCatching { slow.invoke("slow question", conversationId = "c1") } }
        toolStarted.await()
        fast.invoke("fast question", conversationId = "c1")
        gate.complete(Unit)
        val failure = slowRun.await().exceptionOrNull()

        val conflict = assertIs<ConversationVersionConflictException>(failure)
        assertEquals("KAIT-E124", conflict.code)
        assertEquals(VersionedConversation.NO_VERSION, conflict.expectedVersion)
        assertEquals(store.load("c1").version, conflict.actualVersion)
        assertEquals(1, toolRuns.get())
        assertEquals(2, slowModel.requests.size)
        assertEquals(
            listOf("fast question"),
            store.load("c1").messages.filterIsInstance<Message.User>().map { it.text },
        )
    }
}
