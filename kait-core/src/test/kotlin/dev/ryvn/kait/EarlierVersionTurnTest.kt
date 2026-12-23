@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.minutes

/**
 * A turn that 0.2.0-alpha.2 left waiting, as it stood in its store: a booking of 60 ran, and of the next two calls the
 * one of 30 needed no person and the one of 900 waits for one.
 */
class EarlierVersionTurnTest {
    private val store = InMemoryExecutionStore(clock = TestClock(at("10:00")))
    private val alice = Customer("alice")
    private val booked = CopyOnWriteArrayList<Int>()

    private suspend fun storeWaitingTurn() {
        var version = store.saveRun("r1", RunStatus.Running, Json.parseToJsonElement(STATE), RunSnapshot.NO_VERSION)
        val step = StepKey("tool-call:0:0", 0)
        version = store.startStep("r1", step, Json.parseToJsonElement(INTENT), version)
        version = store.completeStep("r1", step, Json.parseToJsonElement(RESULT), version)
        version = store.requestApproval(
            "r1", APPROVAL_ID,
            ApprovalBinding(
                runId = "r1",
                step = StepKey("tool-call:1:1", 0),
                toolName = "create_booking",
                argumentsHash = "sha256:d725d2d7f688f564f1206126c4285c82c9dc689d3997da7324b0985819263c10",
                principal = "alice",
                tenant = "acme",
                domainVersion = "quote@900",
            ),
            Instant.parse("2026-01-05T10:30:00Z"),
            version,
        )
        store.saveRun("r1", RunStatus.Waiting, Json.parseToJsonElement(STATE), version)
    }

    /** The agent the turn was started with, whose rule [counts] the turn's earlier bookings since the update, or not. */
    private fun agent(counts: Boolean, limit: Int = 100): Agent<Customer> = createAgent<Customer> {
        model = TurnScript().model()
        executionStore = store
        tools {
            val rule: ToolApproval<BookingRequest, Customer> = if (counts) {
                requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { request, _ -> "quote@${request.price}" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                    because = { request, earlier -> "${(earlier + request).sumOf { it.price }} in total" },
                    onlyWhen = { request, _, earlier -> (earlier + request).sumOf { it.price } > limit },
                )
            } else {
                requireApproval(
                    principal = { _, customer -> customer.principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { request, _ -> "quote@${request.price}" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                    onlyWhen = { request, _ -> request.price > limit },
                )
            }
            writeTool<BookingRequest>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}:${request.price}" },
                approval = rule,
            ) { request, _, _ ->
                booked += request.price
                "booked for ${request.price}"
            }
        }
    }

    private suspend fun approve(agent: Agent<Customer>, id: String = APPROVAL_ID): Turn =
        agent.resume("r1", alice, aliceOwner, ApprovalDecision.approve(id, by = "manager-bob"))

    private fun outputs(turn: Turn): List<String> =
        assertIs<Turn.Completed>(turn).result.messages.filterIsInstance<Message.ToolOutput>().map { it.text }

    @Test
    fun `a waiting turn of 0_2_0-alpha_2 resumes under the rule it was started with`() = runBlocking {
        storeWaitingTurn()
        val pending = agent(counts = false).pendingApprovals("r1", aliceOwner).single()
        assertEquals(APPROVAL_ID, pending.approvalId)
        assertNull(pending.because)

        val done = approve(agent(counts = false))

        assertEquals(listOf("booked for 60", "booked for 30", "booked for 900"), outputs(done))
        assertEquals(listOf(30, 900), booked)
    }

    @Test
    fun `a waiting turn of 0_2_0-alpha_2 resumes under a rule that counts its earlier writes`() = runBlocking {
        storeWaitingTurn()
        assertEquals("990 in total", agent(counts = true).pendingApprovals("r1", aliceOwner).single().because)

        val done = approve(agent(counts = true))

        assertEquals(listOf("booked for 60", "booked for 30", "booked for 900"), outputs(done))
        assertEquals(listOf(30, 900), booked)
    }

    @Test
    fun `a rule that counts asks about a call the earlier version let through`() = runBlocking {
        storeWaitingTurn()

        val waiting = assertIs<Turn.AwaitingApproval>(approve(agent(counts = true, limit = 80)))

        assertEquals(listOf("b1" to "90 in total"), waiting.approvals.map { it.toolCallId to it.because })
        assertEquals(emptyList(), booked)
        assertIs<Turn.Completed>(approve(agent(counts = true, limit = 80), waiting.approvals.single().approvalId))
        assertEquals(listOf(30, 900), booked)
    }

    private companion object {
        const val APPROVAL_ID = "6165f05d-e357-4af6-909f-4a2a1aec1500"
        const val INTENT = """{"v":1,"tool":"create_booking","argumentsHash":"sha256:1abb4106f07498fa485338869f08aaa6c1ba9f6e51ff61f27d6214e5fa4e708a","idempotencyKey":"book:alice:hotel-1:60","owner":"347cf6c6-d2fe-449f-a174-b24838fccfe2","leaseUntil":"2026-01-05T10:02:30Z"}"""
        const val RESULT = """{"v":1,"outcome":"completed","text":"booked for 60"}"""
        const val STATE = """
            {
            "kaitTurn":5,"owner":{"principal":"alice","tenant":"acme"},"leased":false,"child":null,"phase":"tools",
            "conversationId":null,"conversationMode":null,"conversationVersion":null,
            "messages":[
              {"type":"dev.ryvn.kait.Message.User","text":"Book it"},
              {"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"a1","name":"create_booking","arguments":{"hotel":"hotel-1","price":60}}]},
              {"type":"dev.ryvn.kait.Message.ToolResult","toolCallId":"a1","text":"booked for 60","toolName":"create_booking"},
              {"type":"dev.ryvn.kait.Message.Assistant","text":"","toolCalls":[{"id":"b1","name":"create_booking","arguments":{"hotel":"hotel-1","price":30}},{"id":"b2","name":"create_booking","arguments":{"hotel":"hotel-1","price":900}}]}
            ],
            "messageIds":[0,1,2,3],"discarded":[],"step":1,"reasksUsed":0,"inputTokens":0,"outputTokens":0,
            "completedToolCalls":["create_booking"],"providerAttempts":2,"limitCounts":{},
            "calls":[
              {"id":"b1","name":"create_booking","arguments":{"hotel":"hotel-1","price":30}},
              {"id":"b2","name":"create_booking","arguments":{"hotel":"hotel-1","price":900}}
            ],
            "visibleTools":["create_booking"],"results":{},
            "declarations":[
              "sha256:34e9df46a7927f088c1b4881745ee97a4f6dc96efaecb233690ce07c8a42189a",
              "sha256:34e9df46a7927f088c1b4881745ee97a4f6dc96efaecb233690ce07c8a42189a"
            ],
            "bindings":{
              "1":{"runId":"r1","stepId":"tool-call:1:1","stepVersion":0,"toolName":"create_booking","argumentsHash":"sha256:d725d2d7f688f564f1206126c4285c82c9dc689d3997da7324b0985819263c10","principal":"alice","tenant":"acme","domainVersion":"quote@900"}
            },
            "link":null,"unasked":[0]
            }
        """
    }
}
