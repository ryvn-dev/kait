@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.test.FakeModel
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Serializable
private data class Payout(val invoice: String, val amount: Int)

private class Clerk(val user: String, val tenant: String)

/**
 * A payout agent whose write needs a manager: the requester may not approve their own payout. The model pays each of
 * [invoices] in one step.
 */
private class PayoutDesk(invoices: List<String> = listOf("inv-7"), editable: Boolean = false) {
    val payouts = CopyOnWriteArrayList<String>()
    val amounts = CopyOnWriteArrayList<Int>()
    val store = InMemoryExecutionStore()
    val agent: Agent<Clerk> = createAgent<Clerk> {
        model = FakeModel { request ->
            val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
            if (output == null) {
                ModelResponse(
                    Message.Assistant(
                        "",
                        invoices.mapIndexed { index, invoice ->
                            ToolCall("call_${index + 1}", "pay_invoice", buildJsonObject { put("invoice", invoice); put("amount", 420) })
                        },
                    ),
                    Usage(1, 1),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant("Result: ${output.text}"), Usage(1, 1), FinishReason.Stop)
            }
        }
        executionStore = store
        tools {
            writeTool<Payout>(
                "pay_invoice",
                "Pay an invoice",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { payout, clerk -> "payout:${clerk.tenant}:${payout.invoice}" },
                approval = requireApproval(
                    principal = { _, clerk -> clerk.user },
                    tenant = { _, clerk -> clerk.tenant },
                    domainVersion = { _, _ -> "invoices@1" },
                    approvers = { approval, by -> by.startsWith("manager-") && by != approval.binding.principal },
                    expiresIn = 30.minutes,
                    editable = editable,
                    because = { payout, earlier -> "${(earlier + payout).sumOf { it.amount }} is paid out in this turn" },
                    onlyWhen = { _, _, _ -> true },
                ),
            ) { payout, _, _ ->
                payouts += payout.invoice
                amounts += payout.amount
                "paid ${payout.invoice}"
            }
        }
    }
}

private fun ApplicationTestBuilder.payoutApp(desk: PayoutDesk, tenants: Boolean = false, exposePayloads: Boolean = false) {
    application {
        install(Kait) {
            principalId = { call -> call.request.headers["X-User"] }
            if (tenants) tenantOf = { call -> call.request.headers["X-Tenant"] }
            heartbeatInterval = null
            exposeToolPayloads = exposePayloads
        }
        routing {
            kaitTurns(desk.agent, context = { call ->
                Clerk(call.request.headers["X-User"] ?: "nobody", call.request.headers["X-Tenant"] ?: "kait-ktor")
            })
        }
    }
}

private suspend fun HttpClient.call(
    path: String,
    user: String?,
    body: String? = null,
    tenant: String? = null,
    get: Boolean = false,
): HttpResponse {
    val setup: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
        user?.let { header("X-User", it) }
        tenant?.let { header("X-Tenant", it) }
        if (!get) contentType(ContentType.Application.Json)
        if (body != null) setBody(body)
    }
    return if (get) get(path, setup) else post(path, setup)
}

private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

private fun JsonObject.errorType(): String = getValue("error").jsonObject.text("type")

/** The requester starts a payout; returns the reference the application hands to an approver. */
private suspend fun HttpClient.requestPayout(user: String = "clerk-ann", tenant: String? = null, runId: String = "pay-1"): String {
    val started = call("/turns/$runId", user, """{"message":"Pay invoice inv-7."}""", tenant)
    assertEquals(HttpStatusCode.OK, started.status, started.bodyAsText())
    val pending = started.json().getValue("approvals").jsonArray.single().jsonObject
    return pending.text("approvalRef")
}

class TurnApproverRoutesTest {
    @Test
    fun `an approver changes an editable payout's amount, and the payout runs once with it and says so`() = testApplication {
        val desk = PayoutDesk(editable = true)
        payoutApp(desk)
        val ref = client.requestPayout()
        val id = client.call("/approvals/$ref", "manager-bob", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")

        val invalid = client.call(
            "/approvals/$ref/decisions", "manager-bob", """{"approvalId":"$id","decision":"approve","arguments":{"invoice":"inv-7"}}""",
        )
        val approved = client.call(
            "/approvals/$ref/decisions", "manager-bob",
            """{"approvalId":"$id","decision":"approve","arguments":{"invoice":"inv-7","amount":400}}""",
        )
        val done = client.call("/turns/pay-1/resume", "clerk-ann").json()

        assertEquals(HttpStatusCode.UnprocessableEntity, invalid.status, invalid.bodyAsText())
        assertEquals("arguments_rejected", invalid.json().errorType())
        assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
        assertEquals("completed", done.text("status"))
        assertTrue(done.text("text").startsWith("Result: Note: an approver changed this call's arguments"), done.text("text"))
        assertTrue(done.text("text").endsWith("paid inv-7"), done.text("text"))
        assertEquals(listOf(400), desk.amounts)
        val approval = desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals.single()
        assertEquals(buildJsonObject { put("invoice", "inv-7"); put("amount", 400) }, approval.editedArguments)
    }

    @Test
    fun `changed arguments a tool does not take are 422, arguments that are not an object 400, and nothing is recorded`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val ref = client.requestPayout()
        val id = client.call("/approvals/$ref", "manager-bob", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")

        val notEditable = client.call(
            "/approvals/$ref/decisions", "manager-bob",
            """{"approvalId":"$id","decision":"approve","arguments":{"invoice":"inv-7","amount":400}}""",
        )
        val notAnObject = client.call("/turns/pay-1/decisions", "clerk-ann", """{"approvalId":"$id","decision":"approve","arguments":"400"}""")

        assertEquals(HttpStatusCode.UnprocessableEntity, notEditable.status, notEditable.bodyAsText())
        assertEquals("arguments_rejected", notEditable.json().errorType())
        assertEquals("KAIT-E140", notEditable.json().getValue("error").jsonObject.text("code"))
        assertEquals(HttpStatusCode.BadRequest, notAnObject.status)
        assertEquals(ApprovalState.Pending, desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals.single().state)
        assertEquals(emptyList(), desk.payouts)
    }

    @Test
    fun `the requester starts, a manager the rule accepts lists and approves, the requester resumes and the write runs once`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val ref = client.requestPayout()

        val listed = client.call("/approvals/$ref", "manager-bob", get = true)
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        val pending = listed.json().getValue("approvals").jsonArray.single().jsonObject
        assertEquals("pay_invoice", pending.text("toolName"))
        assertEquals(buildJsonObject { put("invoice", "inv-7"); put("amount", 420) }, pending.getValue("arguments"))

        val approved = client.call("/approvals/$ref/decisions", "manager-bob", """{"approvalId":"${pending.text("approvalId")}","decision":"approve"}""")
        assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
        assertEquals(0, approved.json().getValue("approvals").jsonArray.size)
        assertEquals(emptyList(), desk.payouts)

        val done = client.call("/turns/pay-1/resume", "clerk-ann").json()
        assertEquals("completed", done.text("status"))
        assertEquals("Result: paid inv-7", done.text("text"))
        assertEquals(listOf("inv-7"), desk.payouts)
        assertEquals(HttpStatusCode.Conflict, client.call("/turns/pay-1/resume", "clerk-ann").status)
        assertEquals(listOf("inv-7"), desk.payouts)
    }

    @Test
    fun `an accepted approver sees who requested each call and its domain version, on the list and after a decision`() = testApplication {
        val desk = PayoutDesk(invoices = listOf("inv-7", "inv-8"))
        payoutApp(desk, tenants = true)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay both invoices."}""", tenant = "acme").json()
        val first = started.getValue("approvals").jsonArray.first().jsonObject

        val listed = client.call("/approvals/${first.text("approvalRef")}", "manager-bob", tenant = "acme", get = true).json()
        val left = client.call(
            "/approvals/${first.text("approvalRef")}/decisions", "manager-bob", tenant = "acme",
            body = """{"approvalId":"${first.text("approvalId")}","decision":"approve"}""",
        ).json()

        assertEquals(2, listed.getValue("approvals").jsonArray.size)
        assertEquals(1, left.getValue("approvals").jsonArray.size)
        for (item in listed.getValue("approvals").jsonArray + left.getValue("approvals").jsonArray) {
            assertEquals("clerk-ann", item.jsonObject.text("requestedBy"))
            assertEquals("invoices@1", item.jsonObject.text("domainVersion"))
        }
    }

    @Test
    fun `no answer to the owner or an outsider carries who requested a call or its domain version`() = testApplication {
        val desk = PayoutDesk(invoices = listOf("inv-7", "inv-8"))
        payoutApp(desk, exposePayloads = true)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay both invoices."}""")
        val first = started.json().getValue("approvals").jsonArray.first().jsonObject
        val ref = first.text("approvalRef")
        val decision = """{"approvalId":"${first.text("approvalId")}","decision":"approve"}"""

        val outsider = listOf(
            client.call("/approvals/$ref", "mallory", get = true),
            client.call("/approvals/$ref/decisions", "mallory", decision),
            client.call("/turns/pay-1/approvals", "mallory", get = true),
        )
        val owner = listOf(
            started,
            client.call("/turns/pay-1/approvals", "clerk-ann", get = true),
            client.call("/turns/pay-1/resume", "clerk-ann"),
            client.call("/turns/pay-1/resume/stream", "clerk-ann"),
            client.call("/turns/pay-2/stream", "clerk-ann", """{"message":"Pay both invoices."}"""),
        )

        outsider.forEach { assertEquals(HttpStatusCode.NotFound, it.status) }
        owner.forEach { assertTrue("approvalRef" in it.bodyAsText(), it.bodyAsText()) }
        for (response in outsider + owner) {
            val body = response.bodyAsText()
            listOf("requestedBy", "domainVersion", "invoices@1", "clerk-ann").forEach { assertFalse(it in body, "$it in $body") }
        }
    }

    @Test
    fun `the requester may not approve under a rule that requires someone else, on either route, and the approval stays pending`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val ref = client.requestPayout()
        val id = client.call("/turns/pay-1/approvals", "clerk-ann", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")

        val own = client.call("/turns/pay-1/decisions", "clerk-ann", """{"approvalId":"$id","decision":"approve"}""")
        val asApprover = client.call("/approvals/$ref/decisions", "clerk-ann", """{"approvalId":"$id","decision":"approve"}""")

        assertEquals(HttpStatusCode.Forbidden, own.status)
        assertEquals("approver_refused", own.json().errorType())
        assertEquals(HttpStatusCode.NotFound, asApprover.status)
        assertEquals(ApprovalState.Pending, desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals.single().state)
        assertEquals("awaiting_approval", client.call("/turns/pay-1/resume", "clerk-ann").json().text("status"))
        assertEquals(emptyList(), desk.payouts)
    }

    @Test
    fun `an outsider gets the same not-found as for a missing run on both approver routes, and no arguments`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val ref = client.requestPayout()
        val id = client.call("/approvals/$ref", "manager-bob", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val oldShape = encoder.encodeToString(runIdFor("clerk-ann", "pay-1").toByteArray()) + "." + id
        val unknown = encoder.encodeToString(ByteArray(32) { 7 })
        val decision = """{"approvalId":"$id","decision":"approve"}"""

        val refused = listOf(
            client.call("/approvals/$ref", "mallory", get = true),
            client.call("/approvals/$ref/decisions", "mallory", decision),
        )
        val missing = listOf(
            client.call("/approvals/$oldShape", "manager-bob", get = true),
            client.call("/approvals/$oldShape/decisions", "manager-bob", decision),
            client.call("/approvals/$unknown", "manager-bob", get = true),
            client.call("/approvals/$unknown/decisions", "manager-bob", decision),
            client.call("/approvals/not-a-reference", "manager-bob", get = true),
        )

        for (response in refused + missing) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            val body = response.bodyAsText()
            assertEquals("not_found", Json.parseToJsonElement(body).jsonObject.errorType())
            assertFalse("inv-7" in body, body)
        }
        assertEquals(1, (refused + missing).map { it.bodyAsText() }.distinct().size)
        assertEquals(ApprovalState.Pending, desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals.single().state)
        assertEquals(HttpStatusCode.Unauthorized, client.call("/approvals/$ref", null, get = true).status)
    }

    @Test
    fun `the approvalRef is the store's opaque reference, which reveals nothing, and another store's or run's is refused`() = testApplication {
        val desk = PayoutDesk(invoices = listOf("inv-7", "inv-8"))
        val elsewhere = PayoutDesk()
        payoutApp(desk, tenants = true)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay both invoices."}""", tenant = "acme").json()
        val (first, second) = started.getValue("approvals").jsonArray.map { it.jsonObject }
        val ref = first.text("approvalRef")
        val runId = turnRunIdFor("clerk-ann", "pay-1", tenant = "acme")
        val decoded = runCatching { String(Base64.getUrlDecoder().decode(ref), Charsets.UTF_8) }.getOrDefault("")
        val stored = desk.store.loadRun(runId)!!.approvals.first { it.approvalId == first.text("approvalId") }
        val otherRef = elsewhere.store.let { store ->
            val run = store.saveRun("x", dev.ryvn.kait.RunStatus.Waiting, JsonObject(emptyMap()), dev.ryvn.kait.RunSnapshot.NO_VERSION)
            store.requestApproval("x", "ap", stored.binding.withRunId("x"), stored.expiresAt, run)
            store.approvalReference("x", "ap")!!
        }

        val secrets = listOf(
            runId, "pay-1", "clerk-ann", "acme", first.text("approvalId"), stored.binding.step.id, "pay_invoice", "inv-7",
            stored.binding.argumentsHash,
        )
        secrets.forEach { assertFalse(it in ref || it in decoded, "approvalRef $ref reveals $it") }
        assertEquals(desk.store.approvalReference(runId, first.text("approvalId")), ref)
        assertTrue(ref != second.text("approvalRef"))
        val listed = client.call("/approvals/$ref", "manager-bob", tenant = "acme", get = true)
        assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
        assertEquals(HttpStatusCode.NotFound, client.call("/approvals/$otherRef", "manager-bob", tenant = "acme", get = true).status)
        val crossed = client.call(
            "/approvals/${second.text("approvalRef")}/decisions", "manager-bob", tenant = "acme",
            body = """{"approvalId":"${first.text("approvalId")}","decision":"approve"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, crossed.status)
        val laterRun = client.call("/turns/pay-2", "clerk-ann", """{"message":"Pay both invoices."}""", tenant = "acme").json()
        val fromLaterRun = client.call(
            "/approvals/${laterRun.getValue("approvals").jsonArray.first().jsonObject.text("approvalRef")}/decisions",
            "manager-bob", tenant = "acme", body = """{"approvalId":"${first.text("approvalId")}","decision":"approve"}""",
        )
        assertEquals(HttpStatusCode.BadRequest, fromLaterRun.status)
        val approved = client.call(
            "/approvals/$ref/decisions", "manager-bob", tenant = "acme",
            body = """{"approvalId":"${first.text("approvalId")}","decision":"approve"}""",
        )
        assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
        val states = desk.store.loadRun(runId)!!.approvals.associate { it.approvalId to it.state }
        assertEquals(ApprovalState.Approved, states[first.text("approvalId")])
        assertEquals(ApprovalState.Pending, states[second.text("approvalId")])
    }

    @Test
    fun `an approver's decision for another approval than the reference names is refused and records nothing`() = testApplication {
        val desk = PayoutDesk(invoices = listOf("inv-7", "inv-8"))
        payoutApp(desk)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay both invoices."}""")
        val (first, second) = started.json().getValue("approvals").jsonArray.map { it.jsonObject }

        val crossed = client.call(
            "/approvals/${first.text("approvalRef")}/decisions", "manager-bob",
            """{"approvalId":"${second.text("approvalId")}","decision":"approve"}""",
        )

        assertEquals(HttpStatusCode.BadRequest, crossed.status, crossed.bodyAsText())
        assertEquals("bad_request", crossed.json().errorType())
        val approvals = desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals
        assertEquals(listOf(ApprovalState.Pending, ApprovalState.Pending), approvals.map { it.state })
        assertEquals(emptyList(), desk.payouts)
    }

    @Test
    fun `the owner's answers follow exposeToolPayloads for arguments, and an accepted approver always sees them`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay invoice inv-7."}""").json()
        val ownerViews = listOf(
            started.getValue("approvals").jsonArray.single().jsonObject,
            client.call("/turns/pay-1/approvals", "clerk-ann", get = true).json().getValue("approvals").jsonArray.single().jsonObject,
        )
        val ref = ownerViews.first().text("approvalRef")
        val approverView = client.call("/approvals/$ref", "manager-bob", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject

        ownerViews.forEach { assertEquals(JsonNull, it.getValue("arguments"), it.toString()) }
        ownerViews.forEach { assertEquals(JsonNull, it.getValue("because"), it.toString()) }
        assertFalse("inv-7" in started.toString(), started.toString())
        assertEquals(buildJsonObject { put("invoice", "inv-7"); put("amount", 420) }, approverView.getValue("arguments"))
        assertEquals("420 is paid out in this turn", approverView.text("because"))
    }

    @Test
    fun `with exposeToolPayloads the owner's answers carry the arguments`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk, exposePayloads = true)
        val started = client.call("/turns/pay-1", "clerk-ann", """{"message":"Pay invoice inv-7."}""").json()

        assertEquals(
            buildJsonObject { put("invoice", "inv-7"); put("amount", 420) },
            started.getValue("approvals").jsonArray.single().jsonObject.getValue("arguments"),
        )
    }

    @Test
    fun `an approver's same decision twice counts once and a contrary one is a conflict`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk)
        val ref = client.requestPayout()
        val id = client.call("/approvals/$ref", "manager-bob", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")

        val first = client.call("/approvals/$ref/decisions", "manager-bob", """{"approvalId":"$id","decision":"approve"}""")
        val again = client.call("/approvals/$ref/decisions", "manager-bob", """{"approvalId":"$id","decision":"approve"}""")
        val contrary = client.call("/approvals/$ref/decisions", "manager-eve", """{"approvalId":"$id","decision":"reject","message":"No"}""")

        assertEquals(HttpStatusCode.OK, first.status)
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals(HttpStatusCode.Conflict, contrary.status)
        assertEquals("approval_decided", contrary.json().errorType())
        assertEquals("manager-bob", desk.store.loadRun(runIdFor("clerk-ann", "pay-1"))!!.approvals.single().decidedBy)
        client.call("/turns/pay-1/resume", "clerk-ann")
        assertEquals(listOf("inv-7"), desk.payouts)
    }

    @Test
    fun `an approvalRef that leaked to another tenant is not found there, before the approver rule is asked`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk, tenants = true)
        val ref = client.requestPayout(user = "ann", tenant = "acme")
        val id = client.call("/turns/pay-1/approvals", "ann", tenant = "acme", get = true).json()
            .getValue("approvals").jsonArray.single().jsonObject.text("approvalId")
        val decision = """{"approvalId":"$id","decision":"approve"}"""
        val missing = client.call("/approvals/not-a-reference", "manager-bob", tenant = "acme", get = true).bodyAsText()

        // manager-bob of globex is a principal the rule would accept: only the tenant keeps him out.
        val crossed = listOf(
            client.call("/approvals/$ref", "manager-bob", tenant = "globex", get = true),
            client.call("/approvals/$ref/decisions", "manager-bob", decision, tenant = "globex"),
            client.call("/turns/pay-1/decisions", "ann", decision, tenant = "globex"),
        )

        for (response in crossed) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            val body = response.bodyAsText()
            assertEquals(missing, body)
            assertFalse("inv-7" in body, body)
        }
        val run = desk.store.loadRun(turnRunIdFor("ann", "pay-1", tenant = "acme"))!!
        assertEquals(ApprovalState.Pending, run.approvals.single().state)
        assertEquals(HttpStatusCode.OK, client.call("/approvals/$ref", "manager-bob", tenant = "acme", get = true).status)
        assertEquals(emptyList(), desk.payouts)
    }

    @Test
    fun `with tenantOf two tenants with the same principal id never reach each other's turn`() = testApplication {
        val desk = PayoutDesk()
        payoutApp(desk, tenants = true)
        client.requestPayout(user = "ann", tenant = "acme")

        val foreign = listOf(
            client.call("/turns/pay-1/approvals", "ann", tenant = "globex", get = true),
            client.call("/turns/pay-1/decisions", "ann", """{"approvalId":"x","decision":"approve"}""", tenant = "globex"),
            client.call("/turns/pay-1/resume", "ann", tenant = "globex"),
        )
        for (response in foreign) {
            assertEquals(HttpStatusCode.NotFound, response.status)
            assertEquals("not_found", response.json().errorType())
        }
        val own = client.call("/turns/pay-1", "ann", """{"message":"Pay invoice inv-7."}""", tenant = "globex")
        assertEquals(HttpStatusCode.OK, own.status, own.bodyAsText())
        assertEquals("awaiting_approval", own.json().text("status"))

        val acme = desk.store.loadRun(turnRunIdFor("ann", "pay-1", tenant = "acme"))
        val globex = desk.store.loadRun(turnRunIdFor("ann", "pay-1", tenant = "globex"))
        assertNotNull(acme)
        assertNotNull(globex)
        assertEquals(1, desk.agent.pendingApprovals(turnRunIdFor("ann", "pay-1", tenant = "acme"), turnOwnerFor("ann", tenant = "acme")).size)
        assertEquals("acme", acme.approvals.single().binding.tenant)
        assertEquals("globex", globex.approvals.single().binding.tenant)
        assertTrue(turnRunIdFor("ann", "pay-1", tenant = "acme") != turnRunIdFor("ann", "pay-1", tenant = "globex"))
        assertEquals(HttpStatusCode.Unauthorized, client.call("/turns/pay-2", "ann", """{"message":"Pay."}""").status)
    }
}
