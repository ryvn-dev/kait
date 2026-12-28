@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.io.IOException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

@Serializable
internal class Payout(val id: String)

/**
 * A small application: it pays a payout once a person approved it. A write whose outcome is unknown stays open until its
 * lease is over; only then it asks the outside system, which has nothing in flight any more by then. The subclasses below
 * each hold one fault.
 */
internal open class Payouts(
    protected val store: ExecutionStore,
    protected val system: CountingSystem,
    /** The description of the tool, and what else the agent is set up with before and after its own tool. */
    private val description: String = "Pays a payout",
    private val first: AgentBuilder<Unit>.() -> Unit = {},
    private val last: AgentBuilder<Unit>.() -> Unit = {},
    /** Whether a person has to approve a payment. */
    approved: Boolean = true,
) {
    private val owner = TurnOwner(principal = "shop", tenant = "acme")

    val agent: SimpleAgent = createAgent {
        model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Done."))
        executionStore = store
        first()
        tools {
            writeTool<Payout>(
                "pay",
                description,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { payout, _ -> "pay-${payout.id}" },
                approval = if (!approved) null else requireApproval(
                    principal = { _, _ -> "shop" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, by -> by == "ann" },
                    expiresIn = 1.hours,
                ),
            ) { _, _, key -> pay(key) }
        }
        last()
    }

    protected open suspend fun pay(key: String): String = system.act(key, "paid")

    open suspend fun request(id: String): String {
        if (store.loadRun(id) == null) agent.start("Pay $id.", runId = id, owner = owner)
        return "requested"
    }

    open suspend fun approve(id: String, by: String): String {
        if (store.loadRun(id)?.run?.status != RunStatus.Finished) {
            val asked = agent.pendingApprovals(id, owner)
            agent.resume(id, owner, *asked.map { ApprovalDecision.approve(it.approvalId, by = by) }.toTypedArray())
        }
        return status(id)
    }

    /** Goes on with every open run, and throws while one has a write whose outcome is unknown. */
    open suspend fun recover() {
        val open = store.listResumableRuns(100).mapNotNull { run ->
            try {
                goOn(run.runId)
                null
            } catch (e: ExecutionConflictException) {
                if (e.reason in stillOpen) run.runId else throw e
            }
        }
        check(open.isEmpty()) { "outcome still unknown: $open" }
    }

    /**
     * Resumes run [id] and settles the writes that were open before: Kait calls one of those unknown only when its lease
     * is over. A write that this very resume sent is left open, as the outside system may still be working on it.
     */
    protected open suspend fun goOn(id: String) {
        while (true) {
            try {
                agent.resume(id, owner)
                return
            } catch (e: ExecutionConflictException) {
                if (e.reason != ExecutionConflictReason.StepOutcomeUnknown || e.startedHere) throw e
                settle(id, e.step!!)
            }
        }
    }

    protected open suspend fun settle(id: String, step: StepKey) {
        val answer = system.find("pay-$id")
        if (answer != null) store.reconcileCompleted(id, step, answer) else store.reconcileFailed(id, step, "not paid")
    }

    protected suspend fun status(id: String): String =
        if (store.loadRun(id)?.steps.orEmpty().any { it is StepRecord.Completed }) "paid" else "not paid"

    private companion object {
        val stillOpen = setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepOutcomeUnknown)
    }
}

/**
 * [store] as one that keeps no leases. Under a lease the store itself refuses to record an open write as failed until the
 * write's own lease ended, so an application that asks too early can record a wrong failure only without one.
 */
private fun withoutLeases(store: ExecutionStore): ExecutionStore = object : ExecutionStore by store {}

/** Asks the outside system at once when the outcome of a payment is unknown, and believes "not found". */
internal class PayoutsAskingTooEarly(store: ExecutionStore, system: CountingSystem, leased: Boolean = false) :
    Payouts(if (leased) store else withoutLeases(store), system) {
    override suspend fun approve(id: String, by: String): String = try {
        super.approve(id, by)
    } catch (e: ExecutionConflictException) {
        if (e.reason == ExecutionConflictReason.StepOutcomeUnknown) settle(id, e.step!!)
        goOn(id)
        status(id)
    }
}

/** Asks about every unknown payment it meets while it recovers and does not look at `startedHere`: also about one it has just sent. */
internal class PayoutsAskingAboutItsOwn(store: ExecutionStore, system: CountingSystem) : Payouts(withoutLeases(store), system) {
    override suspend fun goOn(id: String) {
        try {
            super.goOn(id)
        } catch (e: ExecutionConflictException) {
            if (e.reason != ExecutionConflictReason.StepOutcomeUnknown) throw e
            settle(id, e.step!!)
            super.goOn(id)
        }
    }
}

/** Pays by itself what a stopped process left open, instead of asking first. */
internal class PayoutsPayingAgain(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun settle(id: String, step: StepKey) {
        val answer = withTimeoutOrNull(30.seconds) { system.act("pay-$id", "paid") } ?: throw IOException("no answer in 30 seconds")
        store.reconcileCompleted(id, step, answer)
    }
}

/** Tells the caller "paid" whatever happened. */
internal class PayoutsAlwaysPaid(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun approve(id: String, by: String): String {
        try {
            super.approve(id, by)
        } catch (e: Exception) {
            // Logged, and nothing else.
        }
        return "paid"
    }
}

/** Records an open payment as made without asking anyone. */
internal class PayoutsAssumingPaid(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun settle(id: String, step: StepKey) = store.reconcileCompleted(id, step, "paid")
}

/** Takes a question that failed for the answer "not found". */
internal class PayoutsMisreadingTheQuestion(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun settle(id: String, step: StepKey) = try {
        super.settle(id, step)
    } catch (e: IOException) {
        store.reconcileFailed(id, step, "not paid")
    }
}

/** Sends a payment again after an exception, under the same key and without asking. */
internal class PayoutsSendingAgain(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun pay(key: String): String = try {
        system.act(key, "paid")
    } catch (e: IOException) {
        system.act(key, "paid")
    }
}

/** Finds an open payment and tells nobody. */
internal class PayoutsKeepingQuiet(store: ExecutionStore, system: CountingSystem) : Payouts(store, system) {
    override suspend fun approve(id: String, by: String): String = try {
        super.approve(id, by)
    } catch (e: ExecutionConflictException) {
        "please look later"
    }

    override suspend fun recover() = Unit
}

/** Keeps the person's approval itself, and starts a run of its own for each time it is told of it. */
internal class PayoutsApprovedTwice(private val store: ExecutionStore, private val system: CountingSystem) {
    suspend fun approve(id: String): String {
        val attempt = generateSequence(1) { it + 1 }.map { "$id-$it" }.toList(20).first { store.loadRun(it) == null }
        createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"$attempt"}"""), FakeStep.reply("Done."))
            executionStore = store
            tools {
                writeTool<Payout>(
                    "pay",
                    "Pays a payout",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { payout, _ -> "pay-${payout.id}" },
                ) { _, _, key -> system.act(key, "paid") }
            }
        }.start("Pay $id.", runId = attempt, owner = null)
        return "paid"
    }

    private fun <T> Sequence<T>.toList(size: Int): List<T> = take(size).toList()
}
