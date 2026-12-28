@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/** What turn state names since format 3: what a new turn writes, how a format 2 turn still reads, and child ids. */
class TurnFormatThreeTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    private suspend fun paused(script: TurnScript): String =
        assertIs<Turn.AwaitingApproval>(desk.agent(script.model(), store.withoutLeases()).start("Book it", alice, "r1", owner = aliceOwner))
            .approvals.single().approvalId

    private suspend fun state(): JsonObject = store.loadRun("r1")!!.run.state.jsonObject

    private suspend fun rewrite(change: (MutableMap<String, JsonElement>) -> Unit) {
        val stored = store.loadRun("r1")!!.run
        store.saveRun("r1", stored.status, JsonObject(stored.state.jsonObject.toMutableMap().also(change)), stored.version)
    }

    /** The paused state as an earlier version wrote it: format 2, without the fields formats 3 to 6 added. */
    private suspend fun asFormatTwo() = rewrite {
        it.becomeFormatFive()
        it["kaitTurn"] = JsonPrimitive(2)
        it.remove("leased")
        it.remove("child")
        it.remove("link")
        it.remove("unasked")
        it.remove("messageIds")
        it["historySize"] = JsonPrimitive(0)
    }

    @Test
    fun `a new turn writes format 6, leased, with no child and no link`() = runBlocking {
        desk.agent(TurnScript(calls(book("c1"))).model(), store).start("Book it", alice, "r1", owner = aliceOwner)

        val written = state()
        assertEquals(JsonPrimitive(6), written["kaitTurn"])
        assertEquals(JsonPrimitive(true), written["leased"])
        assertEquals(JsonNull, written["child"])
        assertEquals(JsonNull, written["link"])
    }

    @Test
    fun `a paused format 2 turn of the previous version resumes as it paused and writes once`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        val id = paused(script)
        asFormatTwo()

        val turn = desk.agent(script.model(), store).resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

        assertIs<Turn.Completed>(turn)
        assertEquals(listOf("book hotel-1"), desk.ops)
        assertEquals(RunStatus.Finished, store.loadRun("r1")!!.run.status)
        assertEquals(finishedTurnFields, state().keys)
    }

    @Test
    fun `a finished format 2 turn answers RunFinished`() = runBlocking {
        paused(TurnScript(calls(book("c1"))))
        val stored = store.loadRun("r1")!!.run
        store.saveRun(
            "r1", RunStatus.Finished,
            buildJsonObject {
                put("kaitTurn", 2)
                put("owner", buildJsonObject { put("principal", "alice"); put("tenant", "acme") })
                put("phase", "finished")
            },
            stored.version,
        )

        val finished = assertFailsWith<ExecutionConflictException> {
            desk.agent(TurnScript().model(), store).resume("r1", alice, aliceOwner)
        }

        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
    }

    @Test
    fun `damaged state is one coded error, whatever is wrong with it`() = runBlocking {
        val script = TurnScript(calls(book("c1")))
        paused(script)
        val good = state()
        val link = buildJsonObject {
            put("index", 0)
            put("name", "stock")
            put("binding", "b")
            put("childId", "kait:child:v1:00")
            put("call", "11111111-1111-4111-8111-111111111111")
            put("traversal", "22222222-2222-4222-8222-222222222222")
            put("created", false)
            put("recordId", JsonNull)
            put("returned", false)
            put("aliases", buildJsonObject { })
            put("charged", buildJsonObject { put("attempts", 0); put("inputTokens", 0); put("outputTokens", 0) })
        }
        val damages: List<Pair<String, (MutableMap<String, JsonElement>) -> Unit>> = listOf(
            "no lease flag" to { it.remove("leased") },
            "a lease flag in text" to { it["leased"] = JsonPrimitive("no") },
            "no child field" to { it.remove("child") },
            "no link field" to { it.remove("link") },
            "a link past the calls" to { it["link"] = JsonObject(link + ("index" to JsonPrimitive(4))) },
            "a link to a run that is no child" to { it["link"] = JsonObject(link + ("childId" to JsonPrimitive("r9"))) },
            "a link without its charge" to { it["link"] = JsonObject(link - "charged") },
            "a link without its call's id" to { it["link"] = JsonObject(link - "call") },
            "a link whose traversal is no UUID" to { it["link"] = JsonObject(link + ("traversal" to JsonPrimitive("t1"))) },
            "a child of an unleased run" to {
                it["child"] = buildJsonObject {
                    put("parentId", "root")
                    put("step", 0)
                    put("index", 0)
                    put("name", "stock")
                    put("binding", "b")
                    put("depth", 1)
                }
            },
            "a format 7" to { it["kaitTurn"] = JsonPrimitive(7) },
            "a format in text" to { it["kaitTurn"] = JsonPrimitive("3") },
        )
        for ((what, change) in damages) {
            val stored = store.loadRun("r1")!!.run
            store.saveRun("r1", RunStatus.Waiting, good, stored.version)
            rewrite(change)

            val unreadable = assertFailsWith<KaitException>(what) {
                desk.agent(script.model(), store).resume("r1", alice, aliceOwner)
            }

            assertEquals("KAIT-E138", unreadable.code, "$what: ${unreadable.message}")
        }
        assertEquals(emptyList(), desk.ops)
    }

    @Test
    fun `a child run id is never started or resumed through the public calls`() = runBlocking {
        paused(TurnScript(calls(book("c1"))))
        val agent = desk.agent(TurnScript(calls(book("c1"))).model(), store)

        val started = assertFailsWith<ExecutionConflictException> {
            agent.start("Book it", alice, "kait:child:v1:0123", owner = aliceOwner)
        }
        store.saveRun("kait:child:v1:4567", RunStatus.Waiting, state(), RunSnapshot.NO_VERSION)
        val resumed = assertFailsWith<ExecutionConflictException> { agent.resume("kait:child:v1:4567", alice, aliceOwner) }
        val listed = assertFailsWith<ExecutionConflictException> { agent.pendingApprovals("kait:child:v1:4567", aliceOwner) }

        assertEquals(ExecutionConflictReason.RunNotFound, started.reason)
        assertEquals(ExecutionConflictReason.RunNotFound, resumed.reason)
        assertEquals(ExecutionConflictReason.RunNotFound, listed.reason)
        assertEquals(null, store.loadRun("kait:child:v1:0123"))
    }
}
