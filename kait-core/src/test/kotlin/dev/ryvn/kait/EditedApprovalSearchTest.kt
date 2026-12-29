@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** A booking that a person approved with another hotel than the model asked for, under stops, lost answers and repeats. */
class EditedApprovalSearchTest {
    private class Bookings(private val process: CrashTest.Process) {
        private val alice = Customer("alice")
        private val agent = createAgent<Customer> {
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) calls(book("c1", hotel = "hotel-1")) else ModelResponse(Message.Assistant("done"))
            }
            executionStore = process.store
            tools {
                writeTool<BookingRequest>(
                    "create_booking", "Book a hotel at the quoted price",
                    allow = { _, _ -> if (booked()) ToolDecision.Deny("already booked") else ToolDecision.Allow },
                    idempotencyKey = { request, customer -> "book:${customer.principal}:${request.hotel}" },
                    approval = requireApproval(
                        principal = { _, customer -> customer.principal },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { request, _ -> "quote@${request.price}" },
                        approvers = { _, decidedBy -> decidedBy == "manager-bob" },
                        expiresIn = 1.hours,
                        editable = true,
                    ),
                ) { request, _, key -> process.system.act(key, "booked ${request.hotel}") }
            }
        }

        suspend fun ask() {
            if (process.store.loadRun("r1") == null) agent.start("Book it", alice, "r1", owner = aliceOwner)
        }

        suspend fun approveChanged(): Boolean {
            agent.pendingApprovals("r1", aliceOwner).singleOrNull()?.let { asked ->
                val changed = ApprovalDecision.approve(asked.approvalId, by = "manager-bob", arguments = bookingArguments("hotel-2", 200))
                agent.resume("r1", alice, aliceOwner, changed)
            }
            return booked()
        }

        private suspend fun booked(): Boolean = process.store.loadRun("r1")?.steps.orEmpty().any { it is StepRecord.Completed }

        /** Goes on with the turn, once the hotel said how a booking with no known outcome ended. */
        suspend fun recover() {
            val status = process.store.loadRun("r1")?.run?.status ?: return
            if (status == RunStatus.Finished) return
            try {
                agent.resume("r1", alice, aliceOwner)
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown) throw e
                val step = e.step ?: throw e
                val over = !e.startedHere && e.leaseUntil?.let { process.store.now() >= it.plusSeconds(60) } == true
                val answer = process.system.find(BOOKED)
                when {
                    answer != null -> process.store.reconcileCompleted("r1", step, answer)
                    over -> process.store.reconcileFailed("r1", step, "not booked")
                    else -> throw e
                }
                agent.resume("r1", alice, aliceOwner)
            }
        }
    }

    @Test
    fun `no stop, lost answer or repeat books twice, or books the hotel the approver replaced`() = runTest {
        var booked = 0
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { Bookings(this) },
        ) {
            call("ask") { it.ask() }
            call("approve") { it.approveChanged() }
            recover { it.recover() }
            invariant("only the approver's hotel is booked, once at most") {
                assertTrue(system.effects.size <= 1, "${system.effects}")
                system.effects.forEach { key -> assertEquals(BOOKED, key) }
                booked += system.effects.size
            }
        }
        assertTrue(booked > 0, "no history booked anything")
    }

    private companion object {
        const val BOOKED = "book:alice:hotel-2"
    }
}
