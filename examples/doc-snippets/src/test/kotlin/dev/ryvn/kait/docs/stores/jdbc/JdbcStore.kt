@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.jdbc

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.store.jdbc.JdbcConversationStore
import dev.ryvn.kait.store.jdbc.JdbcDialect
import org.sqlite.SQLiteDataSource

suspend fun sqliteStore(chatModel: ChatModel) {
    // region sqlite
    val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:kait.db" }
    val store = JdbcConversationStore(dataSource, JdbcDialect.Sqlite)
    store.createSchema()

    val agent = createAgent {
        model = chatModel
        checkpointer = ConversationStoreCheckpointer(store)
    }
    agent.invoke("Hello", conversationId = "user-42")
    // endregion
}
