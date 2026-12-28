@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class TurnErrorsTest {
    private val clock = TestClock(at("10:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val desk = TurnDesk()
    private val alice = Customer("alice")

    /** A paused turn whose step calls a read and a booking, so its state has calls, results and bindings. */
    private suspend fun pausedState(): JsonObject {
        assertIs<Turn.AwaitingApproval>(
            desk.agent(TurnScript(calls(search("c1"), book("c2"))).model(), store)
                .start("Book it", context = alice, runId = "r1", owner = aliceOwner),
        )
        return store.loadRun("r1")!!.run.state.jsonObject
    }

    private suspend fun damage(change: (MutableMap<String, JsonElement>) -> Unit) {
        val stored = store.loadRun("r1")!!.run
        val fields = stored.state.jsonObject.toMutableMap().also(change)
        store.withRunLease("r1") { store.saveRun("r1", stored.status, JsonObject(fields), stored.version) }
    }

    @Test
    fun `a run that no turn started is refused with a code`() = runBlocking {
        store.saveRun("r1", RunStatus.Running, buildJsonObject { put("mine", 1) }, RunSnapshot.NO_VERSION)

        val notATurn = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript().model(), store).resume("r1", alice, null)
        }

        assertEquals("KAIT-E137", notATurn.code)
    }

    @Test
    fun `damaged or older turn state is one coded error, whatever is wrong with it`() = runBlocking {
        val good = pausedState()
        val damages: List<Pair<String, (MutableMap<String, JsonElement>) -> Unit>> = listOf(
            "older format" to { it["kaitTurn"] = JsonPrimitive(1) },
            "unknown phase" to { it["phase"] = JsonPrimitive("later") },
            "messages not a list" to { it["messages"] = JsonPrimitive("x") },
            "no calls" to { it.remove("calls") },
            "a binding past the calls" to {
                val binding = good.getValue("bindings").jsonObject.values.single()
                it["bindings"] = JsonObject(mapOf("9" to binding))
            },
            "a binding with a text step version" to {
                val binding = good.getValue("bindings").jsonObject.entries.single()
                val broken = JsonObject(binding.value.jsonObject + ("stepVersion" to JsonPrimitive("first")))
                it["bindings"] = JsonObject(mapOf(binding.key to broken))
            },
            "a result under a text index" to { it["results"] = JsonObject(mapOf("first" to good.getValue("results").jsonObject.values.single())) },
            "a step that is not a number" to { it["step"] = JsonPrimitive("two") },
            "declarations not a list" to { it["declarations"] = JsonPrimitive(3) },
        )
        for ((what, change) in damages) {
            store.withRunLease("r1") { store.saveRun("r1", RunStatus.Waiting, good, store.loadRun("r1")!!.run.version) }
            damage(change)

            val unreadable = assertFailsWith<KaitException>(what) {
                desk.agent(TurnScript().model(), store).resume("r1", alice, aliceOwner)
            }

            assertEquals("KAIT-E138", unreadable.code, "$what: ${unreadable.message}")
        }
        // Only the read the start ran: no resume ran anything.
        assertEquals(listOf("search"), desk.ops)
    }

    @Test
    fun `a decision for an approval the run does not have is refused with a code, and none is recorded`() = runBlocking {
        pausedState()
        val pending = store.loadRun("r1")!!.approvals.single()

        val unknown = assertFailsWith<KaitConfigurationException> {
            desk.agent(TurnScript().model(), store).resume(
                "r1", alice, aliceOwner,
                ApprovalDecision.approve(pending.approvalId, by = "manager-bob"),
                ApprovalDecision.approve("no-such-approval", by = "manager-bob"),
            )
        }

        assertEquals("KAIT-E139", unknown.code)
        assertEquals(ApprovalState.Pending, store.loadApproval("r1", pending.approvalId)!!.state)
    }

    @Test
    fun `every turn call without an execution store is refused with its own code`() = runBlocking {
        val agent = desk.agent(TurnScript().model(), null, booking = BookingTool.Plain)

        val codes = listOf(
            assertFailsWith<KaitConfigurationException> { agent.start("Hi", context = alice, runId = "r1", owner = null) },
            assertFailsWith<KaitConfigurationException> { agent.resume("r1", alice, null) },
            assertFailsWith<KaitConfigurationException> { agent.streamTurn("Hi", context = alice, runId = "r1", owner = null).toList() },
            assertFailsWith<KaitConfigurationException> { agent.streamResume("r1", alice, null).toList() },
        ).map { it.code }

        assertEquals(List(4) { "KAIT-E220" }, codes)
    }

    @Test
    fun `an approval that never expires or a lease that never ends is refused when the tool is declared`() {
        val refused = listOf<Pair<Duration, Duration?>>(
            Duration.INFINITE to null,
            Duration.ZERO to null,
            30.minutes to Duration.INFINITE,
            30.minutes to (-1).seconds,
        ).map { (expiresIn, lease) ->
            assertFailsWith<KaitConfigurationException>("expiresIn=$expiresIn lease=$lease") {
                createAgent<Customer> {
                    model = TurnScript().model()
                    executionStore = store
                    tools {
                        requireApproval<BookingRequest>(
                            principal = { _, customer -> customer.principal },
                            tenant = { _, _ -> "acme" },
                            domainVersion = { _, _ -> "v1" },
                            approvers = { _, _ -> true },
                            expiresIn = expiresIn,
                            lease = lease,
                        )
                    }
                }
            }.code
        }

        assertEquals(List(4) { "KAIT-E216" }, refused)
    }
}
