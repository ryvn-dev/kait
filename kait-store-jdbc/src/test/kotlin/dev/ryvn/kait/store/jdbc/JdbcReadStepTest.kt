@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.ReadStepFailedException
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunSnapshot
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FaultyStore
import dev.ryvn.kait.test.StorePoint
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** Read steps over a database: what one process recorded, another reads, and only the first end of two is kept. */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcReadStepTest {
    @Serializable
    data class Outline(val title: String, val score: Double, val parts: List<String>, val note: String? = null)

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val agent = createAgent { model = FakeModel.scripted("unused") }
    private val outline = Outline("Caf\u00e9 \"\u6d77\"", 1.0E10, listOf("a\nb", ""))
    private var blocks = 0

    private fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix = tablePrefix)

    private suspend fun outline(store: ExecutionStore, runId: String = "r1", block: suspend () -> Outline = { outline }): Outline =
        agent.runScope(store, runId) { readStep<Outline>("outline", 1, boundTo = "topic") { blocks++; block() } }

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        process().createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    @Test
    fun `another process reads the recorded result, or the recorded failure, without running the block`() = runBlocking<Unit> {
        assertEquals(outline, outline(process()))
        assertFailsWith<ToolException> { outline(process(), "r2") { throw ToolException("outline", "no topic") } }

        assertEquals(outline, outline(process()) { error("must not run") })
        assertFailsWith<ReadStepFailedException> { outline(process(), "r2") }
        assertEquals(2, blocks)
    }

    @Test
    fun `a save whose answer was lost is read back from the database, and the block is not repeated`() = runBlocking<Unit> {
        val faults = FaultyStore(process()).apply { loseAnswer(StorePoint.StepEnd) }

        assertEquals(outline, outline(faults))

        faults.assertEveryFaultFired()
        assertEquals(1, blocks)
        assertEquals(outline, outline(process()) { error("must not run") })
    }

    @Test
    fun `of two processes that both ran the block the first end stays, and the second is told its own is not stored`() = runBlocking<Unit> {
        val first = outline.copy(title = "first")
        val late = assertFailsWith<ReadStepNotStoredException> {
            outline(process()) {
                this@runBlocking.async { outline(process()) { first } }.await()
                outline
            }
        }

        assertIs<ExecutionConflictException>(late.cause)
        assertEquals(first, outline(process()) { error("must not run") })
        assertEquals(2, blocks)
    }

    @Test
    fun `the run's record shows a read step's end as no write`() = runBlocking<Unit> {
        outline(process())

        val steps = process().runRecord("r1")["events"]!!.jsonArray.map { it.jsonObject }.filter { "\"step." in it.toString() }
        assertEquals(listOf("step.completed" to false), steps.map { it["kind"]!!.jsonPrimitive.content to it["write"]!!.jsonPrimitive.boolean })
    }

    @Test
    fun `under a run lease the next owner reads what the last one recorded`() = runBlocking<Unit> {
        val one: RunLeases = process()
        val two: RunLeases = process()

        one.withRunLease("r1") { outline(one) }

        assertEquals(outline, two.withRunLease("r1") { outline(two) { error("must not run") } })
        assertEquals(1, blocks)
    }

    @Test
    fun `a step that 0_2_0-alpha_2 recorded replays as a durable step and is refused as a read step`() = runBlocking<Unit> {
        val step = StepKey("outline", 1)
        val intent = """{"step":"outline","version":1,"boundTo":"sha256:cbb469a3830443ff39fda7094e140f43cda0a5a91232b67460b0b62aacbdd4b6"}"""
        val created = process().saveRun("r1", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        val started = process().startStep("r1", step, Json.parseToJsonElement(intent), created)
        process().completeStep("r1", step, Json.parseToJsonElement("""{"v":1,"result":"done"}"""), started)

        assertEquals("KAIT-E133", assertFailsWith<KaitConfigurationException> { outline(process()) }.code)
        val replayed = agent.runScope(process(), "r1") {
            durableStep<String>("outline", 1, boundTo = JsonObject(mapOf("room" to Json.parseToJsonElement("\"12\"")))) { error("must not run") }
        }
        assertEquals("done", replayed)
        assertEquals(0, blocks)
    }
}
