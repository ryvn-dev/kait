@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Message
import dev.ryvn.kait.VersionedConversation

/**
 * Bounded, least-recently-used conversation history behind both in-memory stores. Versions come from one counter per
 * history, so a version is never handed out twice, also after a conversation is removed or evicted: a writer holding
 * a version of a forgotten conversation conflicts with every later incarnation of it.
 */
internal class InMemoryHistory(private val maxMessages: Int, maxConversations: Int) {
    private class Stored(val messages: List<Message>, val version: Long)

    private var lastVersion = VersionedConversation.NO_VERSION

    private val conversations = object : LinkedHashMap<String, Stored>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stored>): Boolean =
            size > maxConversations
    }

    init {
        require(maxMessages > 0) { "maxMessages must be positive." }
        require(maxConversations > 0) { "maxConversations must be positive." }
    }

    fun load(conversationId: String): VersionedConversation = synchronized(conversations) {
        val stored = conversations[conversationId]
            ?: return VersionedConversation(emptyList(), VersionedConversation.NO_VERSION)
        VersionedConversation(stored.messages.toList(), stored.version)
    }

    fun compareAndSet(conversationId: String, messages: List<Message>, expectedVersion: Long): Long {
        require(expectedVersion >= 0) {
            "expectedVersion must be VersionedConversation.NO_VERSION (0) or a version returned by load or save; got $expectedVersion."
        }
        val kept = trim(messages)
        synchronized(conversations) {
            val actual = conversations[conversationId]?.version ?: VersionedConversation.NO_VERSION
            if (actual != expectedVersion) {
                throw ConversationVersionConflictException(conversationId, expectedVersion, actual)
            }
            return put(conversationId, kept)
        }
    }

    fun overwrite(conversationId: String, messages: List<Message>) {
        val kept = trim(messages)
        synchronized(conversations) { put(conversationId, kept) }
    }

    fun remove(conversationId: String) {
        synchronized(conversations) { conversations.remove(conversationId) }
    }

    private fun put(conversationId: String, messages: List<Message>): Long {
        val next = ++lastVersion
        conversations[conversationId] = Stored(messages, next)
        return next
    }

    private fun trim(messages: List<Message>): List<Message> {
        var trimmed = if (messages.size > maxMessages) messages.takeLast(maxMessages) else messages
        while (trimmed.firstOrNull() is Message.ToolOutput) {
            trimmed = trimmed.drop(1)
        }
        return trimmed.toList()
    }
}
