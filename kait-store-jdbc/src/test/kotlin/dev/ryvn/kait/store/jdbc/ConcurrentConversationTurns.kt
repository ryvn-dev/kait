@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ConversationStore
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.VersionedConversation
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.ConversationStoreCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcConversationStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertIs

@Serializable
private data class SeatInput(val seat: String)

/** Two agents run one turn each on the same conversation version through a JDBC store; exactly one save may win. */
@Tag(ALSO_WITH_CODEC)
abstract class ConcurrentConversationTurns {

    protected abstract val dialect: JdbcDialect

    protected abstract val tableName: String

    /** A new data source over the same database on every call, as a second application instance would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    @BeforeEach
    fun createTable() {
        prepareStorage()
        runBlocking { newStore().createSchema() }
    }

    @AfterEach
    fun dropTable() {
        disposeStorage()
    }

    @Test
    fun `two agents sharing one store - concurrent turns on one conversation get exactly one version conflict and no run is redone`(): Unit =
        runBlocking {
            val store = newStore()
            val checkpointer = ConversationStoreCheckpointer(store)

            assertOneConflictAndNoRerun(race(checkpointer, checkpointer), store)
        }

    @Test
    fun `two agents on separate store instances over one database - concurrent turns get exactly one version conflict and no run is redone`(): Unit =
        runBlocking {
            val first = newStore()
            val second = newStore()

            assertOneConflictAndNoRerun(race(ConversationStoreCheckpointer(first), ConversationStoreCheckpointer(second)), newStore())
        }

    private fun newStore() = JdbcConversationStore(newDataSource(), dialect, tableName)

    private class Race {
        val booked = AtomicInteger()
        val modelCalls = AtomicInteger()
        private val started = AtomicInteger()
        private val bothLoaded = CompletableDeferred<Unit>()

        /** Holds each run at its first model call until both runs have loaded the same stored version. */
        suspend fun arrive() {
            if (started.incrementAndGet() == 2) bothLoaded.complete(Unit)
            bothLoaded.await()
        }
    }

    private class Outcome(val race: Race, val results: List<Pair<String, Result<*>>>)

    private fun agent(race: Race, checkpointer: Checkpointer) = createAgent {
        model = FakeModel { request ->
            race.modelCalls.incrementAndGet()
            if (request.messages.none { it is Message.ToolOutput }) {
                race.arrive()
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("call_1", "book", buildJsonObject { put("seat", "7A") }))),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("booked"), Usage(1, 1), FinishReason.Stop)
            }
        }
        maxRetries = 0
        this.checkpointer = checkpointer
        tools {
            writeTool<SeatInput>("book", "Book a seat", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                race.booked.incrementAndGet()
                "booked"
            }
        }
    }

    private suspend fun race(first: Checkpointer, second: Checkpointer): Outcome = coroutineScope {
        val race = Race()
        val runs = listOf("first" to first, "second" to second).map { (turn, checkpointer) ->
            async { turn to runCatching { agent(race, checkpointer).invoke(turn, CONVERSATION) } }
        }
        Outcome(race, runs.map { it.await() })
    }

    private suspend fun assertOneConflictAndNoRerun(outcome: Outcome, store: ConversationStore) {
        val failures = outcome.results.filter { it.second.isFailure }
        assertEquals(1, failures.size, "exactly one run loses; outcomes: ${outcome.results}")
        val conflict = assertIs<ConversationVersionConflictException>(failures.single().second.exceptionOrNull())
        assertEquals("KAIT-E124", conflict.code)
        assertEquals(VersionedConversation.NO_VERSION, conflict.expectedVersion)
        assertEquals(2, outcome.race.booked.get(), "each run booked once and the losing run was not re-run")
        assertEquals(4, outcome.race.modelCalls.get(), "two model calls per run, none repeated")
        val winner = outcome.results.single { it.second.isSuccess }.first
        val stored = store.load(CONVERSATION)
        assertEquals(conflict.actualVersion, stored.version)
        assertEquals(listOf(winner), stored.messages.filterIsInstance<Message.User>().map { it.text })
    }

    private companion object {
        const val CONVERSATION = "c1"
    }
}
