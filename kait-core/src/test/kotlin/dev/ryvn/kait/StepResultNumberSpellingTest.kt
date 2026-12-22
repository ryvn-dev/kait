@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.serializer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class QuoteInput(val shop: String)

/** JSON a step or a tool returns keeps its numbers as written, so a call made from a recorded result is the one approved. */
class StepResultNumberSpellingTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val paid = CopyOnWriteArrayList<String>()

    private fun payment(amount: String): JsonObject = Json.parseToJsonElement("""{"to":"shop","lines":[{"amount":$amount}]}""").jsonObject

    private val agent = createAgent<Unit> {
        model = FakeModel.scripted("unused")
        clock = TestClock(at("10:00"))
        tools {
            externalTool(
                "pay", "Pay an amount", buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "pay" },
            ) { arguments, _, _ ->
                paid += arguments.toString()
                "paid"
            }
        }
    }

    private suspend fun KaitRunScope<Unit>.payAfterApproval(arguments: JsonObject): ApprovalCall =
        callAfterApproval("pay", 1, "pay", arguments, "alice", "acme", "invoice@1", at("12:00"))

    private suspend fun <T> recorded(runId: String, serializer: KSerializer<T>, result: T): T {
        agent.runScope(store, runId, Unit) { durableStep("plan", 1, JsonPrimitive("plan"), serializer) { result } }
        return agent.runScope(store, runId, Unit) {
            durableStep("plan", 1, JsonPrimitive("plan"), serializer) { error("a completed step must not run again") }
        }
    }

    @Test
    fun `a payment planned in a durable step is approved once and runs with the digits planned`() = runBlocking {
        for (amount in amounts) {
            paid.clear()
            val runId = "plan-$amount"
            suspend fun resumed() = agent.runScope(store, runId, Unit) {
                payAfterApproval(durableStep<JsonObject>("plan", 1, boundTo = "plan") { payment(amount) })
            }

            val waiting = assertIs<ApprovalCall.Waiting>(resumed())
            store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")

            assertIs<ApprovalCall.Done>(resumed(), "the approval of $amount was not found again")
            assertEquals(listOf(payment(amount).toString()), paid.toList())
        }
    }

    @Test
    fun `every kind of JSON result is read back as written`() = runBlocking {
        for (amount in amounts) {
            val number = Json.parseToJsonElement(amount) as JsonPrimitive
            val line = payment(amount)
            assertEquals(amount, recorded("element-$amount", serializer<JsonElement>(), number).toString())
            assertEquals(amount, recorded("primitive-$amount", serializer<JsonPrimitive>(), number).toString())
            assertEquals("[$amount]", recorded("array-$amount", serializer<JsonArray>(), JsonArray(listOf(number))).toString())
            assertEquals("$line", recorded("nullable-$amount", serializer<JsonObject?>(), line).toString())
            assertEquals("""{"plan":$line}""", store.resultOf("wrapped-$amount", Wrapped, line), "the step's own serializer still applies")
            val call = ToolCall("c1", "pay", line)
            assertEquals("$line", recorded("call-$amount", serializer<ToolCall>(), call).arguments.toString())
        }
        val rest = Json.parseToJsonElement("""{"text":"19.90","none":null,"yes":true}""")
        assertEquals("$rest", recorded("rest", serializer<JsonElement>(), rest).toString())
        assertEquals(JsonNull, recorded("null", serializer<JsonElement>(), JsonNull))
    }

    private suspend fun ExecutionStore.resultOf(runId: String, serializer: KSerializer<JsonObject>, result: JsonObject): String {
        agent.runScope(this, runId, Unit) { durableStep("plan", 1, JsonPrimitive("plan"), serializer) { result } }
        return ((loadRun(runId)!!.stepRecord(StepKey("plan", 1)) as StepRecord.Completed).result as JsonObject).getValue("result").toString()
    }

    private object Wrapped : JsonTransformingSerializer<JsonObject>(JsonObject.serializer()) {
        override fun transformSerialize(element: JsonElement): JsonElement = buildJsonObject { put("plan", element) }
    }

    @Test
    fun `a result that is no JSON number is refused and its step stays started`() = runBlocking {
        val refused = assertFailsWith<KaitConfigurationException> { recorded("nan", serializer<JsonElement>(), JsonPrimitive(Double.NaN)) }

        assertEquals("KAIT-E132", refused.code)
        assertIs<StepRecord.Started>(store.loadRun("nan")!!.stepRecord(StepKey("plan", 1)))
        Unit
    }

    @Test
    fun `a reconciled step returns the digits it was reconciled with`() = runBlocking {
        val plan = StepKey("plan", 1)
        for (amount in amounts) {
            val runId = "reconciled-$amount"
            runCatching {
                agent.runScope(store, runId, Unit) { durableStep<JsonObject>("plan", 1, boundTo = "plan") { error("connection lost") } }
            }
            assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(plan))

            store.reconcileCompleted(runId, plan, payment(amount))

            val read = agent.runScope(store, runId, Unit) {
                durableStep<JsonObject>("plan", 1, boundTo = "plan") { error("a completed step must not run again") }
            }
            assertEquals(payment(amount).toString(), read.toString())
        }
    }

    @Test
    fun `a reconciled tool call returns the digits it was reconciled with`() = runBlocking {
        val step = StepKey("pay", 1)
        for (amount in amounts) {
            val runId = "tool-$amount"
            suspend fun call(): ApprovalCall = agent.runScope(store, runId, Unit) { payAfterApproval(payment(amount)) }
            val waiting = assertIs<ApprovalCall.Waiting>(call())
            store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
            val intent = buildJsonObject { put("tool", "pay") }
            store.startStep(runId, step, intent, store.loadRun(runId)!!.run.version)

            store.reconcileCompleted(runId, step, payment(amount))

            val record = assertIs<StepRecord.Completed>(store.loadRun(runId)!!.stepRecord(step))
            assertEquals(JsonPrimitive(payment(amount).toString()), record.result.jsonObject["text"])
        }
    }

    @Test
    fun `the model reads the digits a read tool returned as JSON`() = runBlocking {
        for (amount in amounts) {
            val reading = createAgent<Unit> {
                model = FakeModel.scripted("unused")
                tools { readTool<QuoteInput, JsonObject>("quote", "Quote a payment") { _ -> payment(amount) } }
            }
            val text = reading.runScope(Unit) { tools.call(ToolCall("c1", "quote", buildJsonObject { put("shop", "shop") }), 0, 0).text }
            assertEquals(payment(amount).toString(), text)
        }
    }

    @Test
    fun `an approver's edited arguments run with the digits the approver wrote`() = runBlocking {
        for (amount in amounts) {
            paid.clear()
            val script = TurnScript(calls(ToolCall("c1", "pay", payment("5"))))
            val turns = createAgent<Unit> {
                model = script.model()
                executionStore = store
                tools {
                    externalTool(
                        "pay", "Pay an amount", buildJsonObject { put("type", "object") },
                        allow = { _, _ -> ToolDecision.Allow },
                        idempotencyKey = { _, _ -> "pay" },
                        approval = requireApproval(
                            principal = { _, _ -> "alice" },
                            tenant = { _, _ -> "acme" },
                            domainVersion = { _, _ -> "invoice@1" },
                            approvers = { _, _ -> true },
                            expiresIn = 30.minutes,
                            editable = true,
                        ),
                    ) { arguments, _, _ ->
                        paid += arguments.toString()
                        "paid"
                    }
                }
            }
            val waiting = assertIs<Turn.AwaitingApproval>(turns.start("Pay", Unit, "edited-$amount", owner = aliceOwner)).approvals.single()
            assertIs<Turn.Completed>(
                turns.resume(
                    "edited-$amount", Unit, aliceOwner,
                    ApprovalDecision.approve(waiting.approvalId, by = "manager-bob", arguments = payment(amount)),
                ),
            )
            assertEquals(listOf(payment(amount).toString()), paid.toList())
        }
    }
}
