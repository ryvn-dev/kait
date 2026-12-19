@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryConversationStore

class InMemoryConversationStoreContractTest : ConversationStoreContract() {
    override fun createStore(): ConversationStore = InMemoryConversationStore(maxMessages = 10_000)
}
