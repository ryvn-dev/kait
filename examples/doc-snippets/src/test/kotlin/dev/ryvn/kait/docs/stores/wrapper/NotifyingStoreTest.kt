@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.stores.wrapper

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.RunStops
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.JdbcDialect
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import org.sqlite.SQLiteDataSource
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class NotifyingStoreTest {
    @TempDir
    lateinit var directory: Path

    private suspend fun sqliteStore(): JdbcExecutionStore {
        val dataSource = SQLiteDataSource().apply { url = "jdbc:sqlite:${directory.resolve("kait.db")}" }
        return JdbcExecutionStore(dataSource, JdbcDialect.Sqlite).also { it.createSchema() }
    }

    private suspend fun answer(store: ExecutionStore, runId: String) =
        createAgent {
            model = FakeModel.scripted("hello")
            executionStore = store
        }.start("hi", runId = runId, owner = null)

    private suspend fun RunRecords.kinds(runId: String): Set<String> =
        runRecord(runId).getValue("events").jsonArray.map { it.jsonObject.getValue("kind").jsonPrimitive.content }.toSet()

    @Test
    fun `the page's wrapper keeps the run record of the store it wraps`() = runBlocking {
        val finished = mutableListOf<String>()
        val inner = sqliteStore()

        answer(inner, "unwrapped")
        answer(NotifyingStore(inner) { finished += it }, "wrapped")

        assertEquals(inner.kinds("unwrapped"), inner.kinds("wrapped"))
        assertEquals(listOf("wrapped"), finished)
    }

    @Test
    fun `the page's wrapper keeps the run leases of the store it wraps`() = runBlocking {
        val store = NotifyingStore(sqliteStore()) {}

        val refused = assertFailsWith<ExecutionConflictException> {
            store.withRunLease("r1") { store.saveRun("r1", RunStatus.Running, buildJsonObject { }, 0) }
            store.checkRunLease("r1")
        }

        assertEquals(ExecutionConflictReason.StaleVersion, refused.reason)
    }

    @Test
    fun `the page's wrapper takes a request to stop a run`() = runBlocking {
        val store = NotifyingStore(sqliteStore()) {}
        store.saveRun("r1", RunStatus.Running, buildJsonObject { }, 0)

        assertEquals("ada", store.stopRun("r1", by = "ada").request.by)
    }

    @Test
    fun `a wrapper that delegates ExecutionStore alone loses all three, as the page says`() = runBlocking {
        val inner = sqliteStore()
        val plain = delegateTo(inner)

        answer(plain, "r1")

        assertFalse(plain is RunLeases)
        assertFalse(plain is RunRecords)
        assertFalse(plain is RunStops)
        assertEquals(setOf("run.created", "run.checkpoint", "run.finished"), inner.kinds("r1"))
    }

    private fun delegateTo(inner: ExecutionStore): ExecutionStore = object : ExecutionStore by inner {}
}
