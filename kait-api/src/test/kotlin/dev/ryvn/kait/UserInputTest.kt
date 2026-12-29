@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A message with files at the entry points of a runtime that knows only text, and how a provider module reads a file. */
class UserInputTest {
    private val asked = CopyOnWriteArrayList<String>()

    /** A runtime written before files: it has none of the members that take a [UserInput]. */
    private val textOnly: Agent<String> = object : Agent<String>(), AgentCalls<String> {
        override val calls: AgentCalls<String> get() = this

        override suspend fun invoke(message: String, context: String, conversationId: String?): AgentResult {
            asked += "$message/$context/$conversationId"
            return AgentResult("hello", emptyList(), Usage(), FinishReason.Stop)
        }

        override fun stream(message: String, context: String, conversationId: String?): Flow<AgentEvent> {
            asked += "$message/$context/$conversationId"
            return flowOf()
        }

        override fun manifest(): JsonObject = unused()

        override suspend fun <T> invokeStructuredOutput(message: String, context: String, output: StructuredOutput<T>, conversationId: String?) =
            unused()

        override suspend fun <T> runScope(context: String, events: (suspend (AgentEvent) -> Unit)?, block: suspend KaitRunScope<String>.() -> T) =
            unused()

        override suspend fun <T> runScope(
            executionStore: ExecutionStore,
            runId: String,
            context: String,
            events: (suspend (AgentEvent) -> Unit)?,
            block: suspend KaitRunScope<String>.() -> T,
        ) = unused()

        private fun unused(): Nothing = throw UnsupportedOperationException()
    }

    @Test
    fun `a runtime that takes no files refuses a message with one and says nothing ran`() = runBlocking {
        val input = UserInput("Look", listOf(InputFile.of(byteArrayOf(1))))
        val ways: Map<String, suspend () -> Any?> = mapOf(
            "invoke" to { textOnly.invoke(input, "ctx") },
            "stream" to { textOnly.stream(input, "ctx").toList() },
            "invokeStructuredOutput" to { textOnly.invokeStructuredOutput(input, "ctx", StructuredOutput(Said.serializer())) },
            "start" to { textOnly.start(input, "ctx", "r1", owner = null) },
            "streamTurn" to { textOnly.streamTurn(input, "ctx", "r1", owner = null).toList() },
        )
        for ((way, call) in ways) {
            val refused = assertFailsWith<KaitConfigurationException>(way) { call() }
            assertEquals("KAIT-E219", refused.code, way)
            assertTrue("takes no files with a message, so $way was refused and nothing ran" in refused.message!!, refused.message)
        }
        assertEquals(emptyList(), asked)
    }

    @Test
    fun `a message without files goes to the call that takes text`() = runBlocking {
        textOnly.invoke(UserInput("Hello"), "ctx", "c1")
        textOnly.stream(UserInput("Hello"), "ctx").toList()
        assertEquals(listOf("Hello/ctx/c1", "Hello/ctx/null"), asked)
    }

    @Test
    fun `messageFile reads from the element of the model call it is in`() = runBlocking {
        val part = FileContentPart("a".repeat(64), 1, "image/png", run = "r1")
        val held = object : MessageFiles() {
            override suspend fun read(part: FileContentPart): ByteArray? = part.run?.let { byteArrayOf(7) }
        }
        assertContentEquals(byteArrayOf(7), withContext(held) { messageFile(part) })
        assertEquals("KAIT-E265", assertFailsWith<KaitConfigurationException> { messageFile(part) }.code)
    }

    @Serializable
    private data class Said(val name: String)
}
