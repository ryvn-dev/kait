@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.InMemoryConversationStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class Alpha1AuditCheckpointerWritersTest {

    @Test
    fun `P2-03 two direct writers that loaded the same version cannot both save`() = runTest {
        val store = InMemoryConversationStore()
        val checkpointer = ConversationStoreCheckpointer(store)
        checkpointer.save("c1", listOf(Message.User("start")))
        val firstSaved = CompletableDeferred<Unit>()
        val secondLoaded = CompletableDeferred<Unit>()

        val first = async {
            runCatching {
                val history = checkpointer.load("c1")
                secondLoaded.await()
                checkpointer.save("c1", history + Message.User("first writer"))
                firstSaved.complete(Unit)
            }
        }
        val second = async {
            runCatching {
                val history = checkpointer.load("c1")
                secondLoaded.complete(Unit)
                firstSaved.await()
                checkpointer.save("c1", history + Message.User("second writer"))
            }
        }

        assertNull(first.await().exceptionOrNull())
        val lost = second.await()
        assertIs<ConversationVersionConflictException>(
            lost.exceptionOrNull(),
            "the second writer overwrote the first: ${store.load("c1").messages}",
        )
        assertEquals(
            listOf<Message>(Message.User("start"), Message.User("first writer")),
            store.load("c1").messages,
        )
    }
}
