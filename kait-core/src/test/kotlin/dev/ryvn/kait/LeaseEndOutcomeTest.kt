@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class LeaseEndOutcomeTest {
    private val turnStep = StepKey("tool-call:0:0", 0)
    private val started = AtomicInteger()

    private fun agent(model: ChatModel, store: ExecutionStore, lease: Duration, book: suspend (BookingRequest) -> String): Agent<Customer> =
        createAgent<Customer> {
            this.model = model
            executionStore = store
            timeout = 10.minutes
            tools {
                writeTool<BookingRequest>(
                    "create_booking",
                    "Book a hotel at the quoted price",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { request, _ -> "quote@${request.price}" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                        lease = lease,
                    ),
                ) { request, _, _ ->
                    started.incrementAndGet()
                    book(request)
                }
            }
        }

    /** Books once, then answers once [answer] completes, so a second resumer can look at the run in between. */
    private fun bookingModel(answer: CompletableDeferred<Unit>): FakeModel = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
            calls(book("c1"))
        } else {
            answer.await()
            ModelResponse(Message.Assistant("done"))
        }
    }

    private suspend fun pausedAndApproved(agent: Agent<Customer>, store: ExecutionStore) {
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book it", context = Customer("alice"), runId = "r1", owner = aliceOwner))
        store.decideApproval("r1", paused.approvals.single().approvalId, approved = true, decidedBy = "manager-bob")
    }

    /** The turn stayed [open] for its started step, and [model] read that the call's outcome is unknown. */
    private fun assertUnknownOutput(open: ExecutionConflictException, model: FakeModel) {
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, open.reason)
        val output = model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single()
        assertTrue(output.isError, output.text)
        assertTrue("lease" in output.text && "unknown" in output.text, output.text)
    }

    @Test
    fun `a handler that catches its cancellation at the lease end and throws ends the call unknown, not failed`() = runTest {
        val store = InMemoryExecutionStore(clock = VirtualStoreClock(testScheduler, at("10:00")))
        val answer = CompletableDeferred<Unit>()
        val model = bookingModel(answer)
        val swallowing: suspend (BookingRequest) -> String = { request ->
            try {
                delay(5.minutes)
                "booked ${request.hotel}"
            } catch (e: Exception) {
                throw ToolException("create_booking", "the booking service call failed: ${e.message}")
            }
        }
        pausedAndApproved(agent(model, store, 1.minutes, swallowing), store)

        val owner = async {
            assertFailsWith<ExecutionConflictException> {
                agent(model, store, 1.minutes, swallowing).resume("r1", Customer("alice"), aliceOwner)
            }
        }
        testScheduler.advanceTimeBy(61.seconds)

        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep))
        val second = assertFailsWith<ExecutionConflictException> {
            agent(model, store, 1.minutes, swallowing).resume("r1", Customer("alice"), aliceOwner)
        }
        assertEquals(ExecutionConflictReason.StepRunning, second.reason, "the owner's turn is still at work")
        answer.complete(Unit)
        assertUnknownOutput(owner.await(), model)
        assertEquals(1, started.get())
        assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep))
    }

    @Test
    fun `a handler that blocks past its lease end and returns ends the call unknown, not completed`(): Unit = runBlocking {
        withTimeout(30.seconds) {
            val store = InMemoryExecutionStore()
            val answer = CompletableDeferred<Unit>()
            val model = bookingModel(answer)
            val lease = 300.milliseconds
            val blocking: suspend (BookingRequest) -> String = { request ->
                Thread.sleep(lease.inWholeMilliseconds * 3)
                "booked ${request.hotel}"
            }
            pausedAndApproved(agent(model, store, lease, blocking), store)

            val owner = async(Dispatchers.IO) {
                assertFailsWith<ExecutionConflictException> {
                    agent(model, store, lease, blocking).resume("r1", Customer("alice"), aliceOwner)
                }
            }
            while (started.get() == 0) delay(5)
            delay(lease * 2)
            val second = assertFailsWith<ExecutionConflictException> {
                agent(model, store, lease, blocking).resume("r1", Customer("alice"), aliceOwner)
            }
            assertEquals(ExecutionConflictReason.StepRunning, second.reason, "the owner's turn is still at work")
            answer.complete(Unit)

            assertUnknownOutput(owner.await(), model)
            assertEquals(1, started.get())
            assertIs<StepRecord.Started>(store.loadRun("r1")!!.stepRecord(turnStep))
        }
    }

    @Test
    fun `a handler that blocks the only thread past its lease end ends the call unknown`(): Unit = runBlocking {
        val store = InMemoryExecutionStore()
        val model = bookingModel(CompletableDeferred(Unit))
        val agent = agent(model, store, 300.milliseconds) { request ->
            Thread.sleep(900)
            "booked ${request.hotel}"
        }
        pausedAndApproved(agent, store)

        val open = assertFailsWith<ExecutionConflictException> { agent.resume("r1", Customer("alice"), aliceOwner) }

        assertUnknownOutput(open, model)
    }

    @Test
    fun `a handler that returns after the recorded lease end ends the call unknown though the store's time arrives late`(): Unit = runBlocking {
        val store = InMemoryExecutionStore()
        val slowTime = object : RunLeases by store {
            override suspend fun now(): Instant = store.now().also { delay(600) }
        }
        val model = bookingModel(CompletableDeferred(Unit))
        val agent = agent(model, slowTime, 3.seconds) {
            val intent = store.loadRun("r1")!!.stepRecord(turnStep)!!.intent!!.jsonObject
            val leaseUntil = Instant.parse(intent.getValue("leaseUntil").jsonPrimitive.content)
            delay(java.time.Duration.between(Instant.now(), leaseUntil).toMillis() + 250)
            "booked"
        }
        pausedAndApproved(agent, slowTime)

        val open = assertFailsWith<ExecutionConflictException> { agent.resume("r1", Customer("alice"), aliceOwner) }

        assertUnknownOutput(open, model)
    }
}
