@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.core.InMemoryConversationStore

class InMemoryConversationStoreContractTest : ConversationStoreContract() {
    override fun createStore(): ConversationStore =
        InMemoryConversationStore(maxMessages = 10_000, maxConversations = MAX_CONVERSATIONS)

    override suspend fun forget(store: ConversationStore, conversationId: String) {
        repeat(MAX_CONVERSATIONS) { index ->
            store.save("filler-$index", listOf(Message.User("filler")), VersionedConversation.NO_VERSION)
        }
    }

    private companion object {
        const val MAX_CONVERSATIONS = 16
    }
}
