@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.records

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRunScope
import dev.ryvn.kait.PendingApproval
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.RecoveredTurn
import dev.ryvn.kait.core.StoreRunScope
import dev.ryvn.kait.core.childAgent
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.recordedWrite
import dev.ryvn.kait.core.recoverTurns
import dev.ryvn.kait.core.runScope
import dev.ryvn.kait.core.stopRun
import dev.ryvn.kait.decide
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

@Serializable
data class PinnedLookup(val city: String)

@Serializable
data class PinnedBooking(val hotel: String)

@Serializable
data class PinnedRefund(val order: String, val amount: Long)

/** The time of a store under a [StoredBytesContract]: it stands still until a scenario moves it, always before the time of a database. */
internal class PinnedClock(@Volatile private var now: Instant = Instant.parse("2020-01-05T10:00:00Z")) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now

    fun advance(by: Duration) {
        now = now.plus(by)
    }
}

/**
 * What the runtime stores for runs of every kind, byte for byte: each call it makes of its store, in order and with what it
 * passes, and what the storage holds at the end, compared with a file kept from before a change of the runtime. A change
 * that stores another byte, asks the store in another order or checks a lease elsewhere fails here, and says nothing about
 * whether that is wrong.
 *
 * What differs from one run to the next is replaced: random ids by their number, measured times, waits with jitter, the time
 * of a database and the hash of the configuration, which holds the version of Kait. On a difference the test writes what it found to
 * `build/stored-bytes`; when the difference is meant, that file replaces the one in `src/test/resources/stored-bytes`.
 */
abstract class StoredBytesContract {
    /**
     * A store over new, empty storage, at the time of [clock], with a reader of what that storage holds. [endLeases] ends the
     * run leases of a store that times them by another clock.
     */
    internal class Storage(
        val store: ExecutionStore,
        val endLeases: () -> Unit = {},
        val content: suspend (runs: Set<String>, totals: Set<String>) -> List<String>,
    )

    /** Whether the calls of the store are compared too; without them, what the callers got and what the storage holds. */
    protected open val withCalls: Boolean get() = true

    internal abstract fun open(clock: Clock): Storage

    private val owner = TurnOwner(principal = "sam", tenant = "acme")
    private val call = StepKey("tool-call:0:0", 0)

    /** One run of a scenario: its [store] and [clock], and the tools its agents have. */
    internal inner class Stage(val store: LoggedStore, private val clock: PinnedClock, private val endLeases: () -> Unit) {
        var booking: suspend (hotel: String) -> String = { "booked $it" }

        private var pending: List<PendingApproval> = emptyList()

        /** The approval that the last turn paused for. */
        val pendingId: String get() = pending.single().approvalId

        /** Lets an hour pass, in which every lease and approval ends. */
        fun anHourLater() {
            clock.advance(Duration.ofHours(1))
            endLeases()
        }

        fun agent(vararg steps: FakeStep): Agent<Unit> = agent(FakeModel.ofSteps(*steps))

        fun agent(model: FakeModel, child: Agent<Unit>? = null): Agent<Unit> = createAgent<Unit> {
            this.model = model
            executionStore = store
            maxRetries = 0
            tools {
                readTool<PinnedLookup>("find_hotel", "Finds a hotel.") { "Grand in ${it.city}" }
                writeTool<PinnedBooking>(
                    "book_hotel", "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                    handler = { booking, _, _ -> booking(booking.hotel) },
                )
                writeTool<PinnedBooking>(
                    "book_after_approval", "Books the hotel once a person approved it.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, _ -> "approved:${booking.hotel}" },
                    approval = requireApproval(
                        principal = { _, _ -> owner.principal },
                        tenant = { _, _ -> owner.tenant },
                        domainVersion = { _, _ -> "rates@1" },
                        approvers = { _, by -> by.startsWith("manager") },
                        expiresIn = 30.minutes,
                        editable = true,
                    ),
                    handler = { booking, _, _ -> booking(booking.hotel) },
                )
                writeTool<PinnedRefund>(
                    "refund", "Refunds an order.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                    limits = listOf(limitTotal(max = 100, key = { _, _ -> "refunds/sam" }, amount = { refund, _ -> refund.amount })),
                    handler = { refund, _, _ -> booking(refund.order) },
                )
            }
            if (child != null) childAgent("travel_desk", child, "Books trips.") { _, _ -> ToolDecision.Allow }
        }

        /** Writes down what the caller of [block] gets. */
        suspend fun caller(what: String, block: suspend () -> Any?) {
            store.write("# $what")
            val got = try {
                shown(block().also { if (it is Turn.AwaitingApproval) pending = it.approvals })
            } catch (e: CancellationException) {
                "cancelled"
            } catch (e: Throwable) {
                failure(e)
            }
            store.write("# $what: $got")
        }

        private fun shown(value: Any?): String = when (value) {
            is Turn.Completed -> "completed '${value.result.text}'"
            is Turn.AwaitingApproval -> "awaits ${value.approvals.size}"
            is Turn.Stopped -> "stopped, resumable ${value.request.resumable}"
            is ApprovalCall.Waiting -> "waits"
            is ApprovalCall.Done -> "done ${value.result.outcome} '${value.result.text}'"
            is ApprovalCall.Unknown -> "unknown ${value.unknown}"
            is RecoveredTurn.Resumed -> "resumed: ${shown(value.turn)}"
            is RecoveredTurn.NeedsAPerson -> "needs a person for ${value.openWrites.map { it.toolName }}"
            is RecoveredTurn.Refused -> "refused: ${failure(value.error)}"
            is RecoveredTurn.StillRunning -> "still running until ${value.until}"
            is List<*> -> value.map(::shown).toString()
            else -> value.toString()
        }

        suspend fun started(agent: Agent<Unit>, runId: String = "r1") =
            caller("start") { agent.start("Book the Grand", Unit, runId, owner = owner) }

        suspend fun resumed(agent: Agent<Unit>, vararg decisions: ApprovalDecision, runId: String = "r1") =
            caller("resume") { agent.resume(runId, Unit, owner, *decisions) }

        /** The approval that run [runId] asked for last. */
        suspend fun approvalOf(runId: String): String = store.loadRun(runId)!!.approvals.last().approvalId

        suspend fun scope(leased: Boolean = false, runId: String = "s1", agent: Agent<Unit> = agent(), block: suspend KaitRunScope<Unit>.() -> Any?) =
            caller(if (leased) "scope under a lease" else "scope") {
                if (leased) store.withRunLease(runId) { agent.runScope(store, runId, Unit, block = block) } else agent.runScope(store, runId, Unit, block = block)
            }
    }

    private fun lookup() = FakeStep.toolCall("find_hotel", buildJsonObject { put("city", "Oslo") })

    private fun hotel(name: String = "Grand"): JsonObject = buildJsonObject { put("hotel", name) }

    private fun book(name: String = "Grand") = FakeStep.toolCall("book_hotel", hotel(name))

    private fun bookApproved(name: String = "Grand") = FakeStep.toolCall("book_after_approval", hotel(name))

    private fun refund(order: String, amount: Long) =
        FakeStep.toolCall("refund", buildJsonObject { put("order", order); put("amount", amount) })

    private fun reply(text: String = "Done.") = FakeStep.reply(text)

    @Test
    fun `a turn whose write completes`() = pinned("turn-write-completed") {
        started(agent(lookup(), book(), reply()))
        resumed(agent())
    }

    @Test
    fun `a turn whose write says that nothing happened`() = pinned("turn-write-failed") {
        booking = { throw ToolException("book_hotel", "The hotel is full.") }
        started(agent(book(), reply()))
    }

    @Test
    fun `a turn whose write ends unknown and is reconciled as completed`() = pinned("turn-write-unknown-reconciled-completed") {
        booking = { throw IOException("reset") }
        val agent = agent(book(), reply(), reply())
        started(agent)
        resumed(agent)
        anHourLater()
        resumed(agent)
        caller("reconcile") { store.reconcileCompleted("r1", call, "booked by hand") }
        resumed(agent)
    }

    @Test
    fun `a turn whose write ends unknown and is reconciled as failed`() = pinned("turn-write-unknown-reconciled-failed") {
        booking = { throw IOException("reset") }
        val agent = agent(book(), reply(), reply())
        started(agent)
        caller("reconcile early") { store.reconcileFailed("r1", call, "The hotel has no booking.") }
        anHourLater()
        caller("reconcile") { store.reconcileFailed("r1", call, "The hotel has no booking.") }
        resumed(agent)
    }

    @Test
    fun `a turn whose write is approved`() = pinned("turn-approval-granted") {
        val agent = agent(lookup(), bookApproved(), reply())
        started(agent)
        resumed(agent)
        resumed(agent, ApprovalDecision.approve(pendingId, by = "manager-ann"))
    }

    @Test
    fun `a turn whose write is approved with other arguments`() = pinned("turn-approval-edited") {
        val agent = agent(bookApproved(), reply())
        started(agent)
        resumed(agent, ApprovalDecision.approve(pendingId, by = "manager-ann", arguments = hotel("Ritz"), note = "The Grand is full."))
    }

    @Test
    fun `a turn whose write is rejected`() = pinned("turn-approval-denied") {
        val agent = agent(bookApproved(), reply())
        started(agent)
        resumed(agent, ApprovalDecision.reject(pendingId, by = "manager-ann", message = "Too expensive."))
    }

    @Test
    fun `a turn whose approval expires`() = pinned("turn-approval-expired") {
        val agent = agent(bookApproved(), reply())
        started(agent)
        anHourLater()
        resumed(agent)
    }

    @Test
    fun `a turn whose approved write ends unknown`() = pinned("turn-approval-unknown") {
        booking = { throw IOException("reset") }
        val agent = agent(bookApproved(), reply(), reply())
        started(agent)
        resumed(agent, ApprovalDecision.approve(pendingId, by = "manager-ann"))
        anHourLater()
        caller("reconcile") { store.reconcileCompleted("r1", call, "booked by hand") }
        resumed(agent)
    }

    @Test
    fun `a turn that hands work to a child agent`() = pinned("turn-child-completed") {
        val child = agent(book(), reply("Booked the Grand."))
        started(agent(FakeModel.ofSteps(delegate(), reply()), child))
    }

    @Test
    fun `a turn whose child agent waits for a person`() = pinned("turn-child-approval") {
        val child = agent(bookApproved(), reply("Booked the Grand."))
        val parent = agent(FakeModel.ofSteps(delegate(), reply()), child)
        started(parent)
        resumed(parent, ApprovalDecision.approve(pendingId, by = "manager-ann"))
    }

    @Test
    fun `a turn whose child agent leaves a write unknown`() = pinned("turn-child-unknown") {
        booking = { throw IOException("reset") }
        val child = agent(book(), reply("Booked the Grand."))
        val parent = agent(FakeModel.ofSteps(delegate(), reply()), child)
        started(parent)
        anHourLater()
        caller("reconcile") { store.reconcileCompleted(store.runs.first { it != "r1" }, call, "booked by hand") }
        resumed(parent)
    }

    private fun delegate() = FakeStep.toolCall("travel_desk", buildJsonObject { put("message", "Book the Grand") })

    @Test
    fun `a turn stopped for good while it waits`() = pinned("turn-stopped-waiting") {
        val agent = agent(bookApproved(), reply())
        started(agent)
        caller("stop") { store.stopRun("r1", by = "ann", reason = "Not needed.").stopped }
        resumed(agent)
    }

    @Test
    fun `a turn stopped for good while it writes`() = pinned("turn-stopped-writing") {
        booking = { store.stopRun("r1", by = "ann"); "booked $it" }
        started(agent(book(), book("Ritz"), reply()))
    }

    @Test
    fun `a turn stopped while it writes and resumed`() = pinned("turn-stopped-resumed") {
        booking = { store.stopRun("r1", by = "ann", resumable = true); "booked $it" }
        val agent = agent(book(), reply())
        started(agent)
        resumed(agent)
    }

    @Test
    fun `a turn whose writes come to a limit`() = pinned("turn-limit") {
        started(agent(refund("a", 60), refund("b", 60), refund("c", 40), reply()))
    }

    @Test
    fun `a turn whose unknown write holds its amount until it is reconciled`() = pinned("turn-limit-held") {
        booking = { throw IOException("reset") }
        val agent = agent(refund("a", 60), reply(), reply())
        started(agent)
        booking = { "refunded $it" }
        started(agent(refund("b", 60), reply()), runId = "r2")
        anHourLater()
        caller("reconcile") { store.reconcileFailed("r1", call, "Nothing was refunded.") }
        started(agent(refund("c", 60), reply()), runId = "r3")
        resumed(agent)
    }

    @Test
    fun `a leased turn that another worker takes over`() = pinned("turn-taken-over") {
        val inHandler = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        booking = { inHandler.complete(Unit); answer.await(); "booked $it" }
        val model = FakeModel.ofSteps(book(), reply())
        coroutineScope {
            val first = async(Dispatchers.Default) { started(agent(model)) }
            inHandler.await()
            caller("recover while it runs") { agent(model).recoverTurns { } }
            anHourLater()
            caller("recover") { agent(model).recoverTurns { } }
            answer.complete(Unit)
            first.await()
        }
        caller("reconcile") { store.reconcileCompleted("r1", call, "booked by the first worker") }
        caller("recover after it was reconciled") { agent(model).recoverTurns { } }
    }

    private val booked: suspend KaitRunScope<Unit>.() -> Any? = {
        val plain = durableStep<String>("plain", 1, boundTo = "order-1") { "paid" }
        val typed = durableStep<PinnedRefund>("typed", 2, boundTo = buildJsonObject { put("order", "a"); put("amount", 19.90) }) { PinnedRefund("a", 5) }
        val inside = durableStep<String>("with a write", 1, boundTo = "order-2") {
            tools.call(ToolCall("c1", "book_hotel", hotel()), step = 0, index = 0).text
        }
        val child = childScope { durableStep<String>("in a child scope", 1, boundTo = "order-3") { "shipped" } }
        listOf(plain, typed, inside, child)
    }

    @Test
    fun `durable steps that complete and are read back`() = pinned("scope-durable-completed") {
        scope(block = booked)
        scope(block = booked)
        caller("finish") { store.finishRun("s1") }
    }

    @Test
    fun `durable steps under a run lease`() = pinned("scope-durable-leased") {
        scope(leased = true, block = booked)
        scope(leased = true, block = booked)
        scope(block = booked)
    }

    @Test
    fun `a durable step that fails for good and one that is tried again`() = pinned("scope-durable-failed") {
        repeat(2) {
            scope {
                caller("failing step") { durableStep<String>("failing", 1, boundTo = "order-1") { throw ToolException("pay", "The card was refused.") } }
                var attempts = 0
                durableStep<String>("retried", 1, boundTo = "order-1", retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds)) {
                    if (++attempts < 3) throw IOException("reset")
                    "paid at attempt $attempts"
                }
            }
        }
    }

    @Test
    fun `durable steps left unknown and reconciled either way`() = pinned("scope-durable-unknown") {
        val open: suspend KaitRunScope<Unit>.() -> Any? = {
            caller("step a") { durableStep<String>("a", 1, boundTo = "order-1") { throw IOException("reset") } }
            caller("step b") { durableStep<String>("b", 1, boundTo = "order-2") { throw IOException("reset") } }
            caller("step c") {
                durableStep<String>("c", 1, boundTo = "order-3", retry = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)) {
                    throw IOException("reset")
                }
            }
        }
        scope(leased = true, block = open)
        scope(leased = true, block = open)
        caller("reconcile a") { store.reconcileCompleted("s1", StepKey("a", 1), "paid by hand") }
        caller("reconcile b") { store.reconcileFailed("s1", StepKey("b", 1), "Nothing was paid.") }
        scope(leased = true, block = open)
    }

    @Test
    fun `a durable step whose write inside ends unknown`() = pinned("scope-durable-write-unknown") {
        booking = { throw IOException("reset") }
        val step: suspend KaitRunScope<Unit>.() -> Any? = {
            durableStep<String>("with a write", 1, boundTo = "order-1") {
                tools.call(ToolCall("c1", "book_hotel", hotel()), step = 0, index = 0)
                "returned"
            }
        }
        scope(block = step)
        scope(block = step)
    }

    @Test
    fun `durable steps refused for their input, their result and the step around them`() = pinned("scope-durable-refused") {
        scope {
            durableStep<String>("bound", 1, boundTo = "order-1") { "paid" }
            caller("other input") { durableStep<String>("bound", 1, boundTo = "order-2") { "paid again" } }
            caller("another type") { durableStep<Long>("bound", 1, boundTo = "order-1") { 1 } }
            caller("no number") { durableStep<Double>("unencodable", 1, boundTo = "order-1") { Double.NaN } }
            caller("no number again") { durableStep<Double>("unencodable", 1, boundTo = "order-1") { 1.0 } }
            caller("write in a read step") { readStep<String>("reading", 1, boundTo = "order-1") { durableStep<String>("inner", 1, boundTo = "x") { "paid" } } }
            caller("around a failing step") {
                durableStep<String>("outer", 1, boundTo = "order-1") {
                    caller("inner step") { durableStep<String>("inner", 1, boundTo = "x") { throw IOException("reset") } }
                    "returned"
                }
            }
        }
    }

    @Test
    fun `a durable step cancelled in its block`() = pinned("scope-durable-cancelled") {
        coroutineScope {
            val inside = CompletableDeferred<Unit>()
            val worker = launch(Dispatchers.Default) {
                scope(leased = true) { durableStep<String>("slow", 1, boundTo = "order-1") { inside.complete(Unit); awaitCancellation() } }
            }
            inside.await()
            worker.cancel()
            worker.join()
        }
        scope(leased = true) { durableStep<String>("slow", 1, boundTo = "order-1") { "paid" } }
    }

    @Test
    fun `read steps that end every way and are read back`() = pinned("scope-read-steps") {
        val twice = ToolRetryPolicy.Transient(maxAttempts = 2, initialBackoff = 1.milliseconds)
        val reading: suspend KaitRunScope<Unit>.() -> Any? = {
            caller("found") { readStep<PinnedLookup>("found", 1, boundTo = "Oslo") { PinnedLookup("Oslo") } }
            caller("with a tool") { readStep<String>("with a tool", 1, boundTo = "Oslo") { tools.call(ToolCall("c1", "find_hotel", buildJsonObject { put("city", "Oslo") }), 0, 0).text } }
            caller("permanent") { readStep<String>("permanent", 1, boundTo = "Oslo") { throw ToolException("find", "There is no such city.") } }
            caller("used up") { readStep<String>("used up", 1, boundTo = "Oslo", retry = twice) { throw IOException("reset") } }
            caller("open") { readStep<String>("open", 1, boundTo = "Oslo") { throw IOException("reset") } }
            caller("no number") { readStep<Double>("no number", 1, boundTo = "Oslo") { Double.NaN } }
            caller("other input") { readStep<PinnedLookup>("found", 1, boundTo = "Rome") { PinnedLookup("Rome") } }
        }
        scope(leased = true, block = reading)
        scope(leased = true, block = reading)
        caller("finish") { store.withRunLease("s1") { store.finishRun("s1") } }
        scope(block = { readStep<PinnedLookup>("found", 1, boundTo = "Oslo") { PinnedLookup("Rome") } })
    }

    private val approvedCall: suspend KaitRunScope<Unit>.() -> Any? = {
        callAfterApproval(
            "book", 1, "book_hotel", hotel(), principal = "sam", tenant = "acme", domainVersion = "rates@1",
            expiresAt = Instant.parse("2020-01-05T10:30:00Z"),
        )
    }

    @Test
    fun `an approved call of a run scope`() = pinned("scope-approval-granted") {
        scope(block = approvedCall)
        scope {
            durableStep<String>("beside", 1, boundTo = "order-1") { "paid" }
            approvedCall()
        }
        caller("decide") { store.decideApproval("s1", approvalOf("s1"), approved = true, decidedBy = "manager-ann")?.state }
        scope(block = approvedCall)
        scope(block = approvedCall)
    }

    @Test
    fun `a denied call of a run scope and one whose approval expires`() = pinned("scope-approval-denied") {
        scope(leased = true, block = approvedCall)
        caller("decide") { store.decideApproval("s1", approvalOf("s1"), approved = false, decidedBy = "manager-ann")?.state }
        scope(leased = true, block = approvedCall)
        scope(runId = "s2", block = approvedCall)
        anHourLater()
        scope(runId = "s2", block = approvedCall)
    }

    @Test
    fun `turn steps that complete and wait for a person`() = pinned("scope-turn-steps") {
        val agent = agent(book(), reply("Booked the Grand."), bookApproved("Ritz"), reply("Booked the Ritz."))
        val turns: suspend KaitRunScope<Unit>.() -> Any? = {
            listOf(turnStep("first", 1, "Book the Grand", owner), turnStep("second", 1, "Book the Ritz", owner))
        }
        scope(agent = agent, block = turns)
        val waiting = store.runs.toList().first { store.loadRun(it)!!.approvals.isNotEmpty() }
        caller("decide") { agent.decide(waiting, owner, ApprovalDecision.approve(approvalOf(waiting), by = "manager-ann")) }
        scope(agent = agent, block = turns)
        scope(agent = agent, block = turns)
    }

    @Test
    fun `a run scope asked to stop and opened again`() = pinned("scope-stopped") {
        scope(leased = true) {
            durableStep<String>("before", 1, boundTo = "order-1") { store.stopRun("s1", by = "ann", resumable = true); "paid" }
            caller("step after the request") { durableStep<String>("after", 1, boundTo = "order-1") { "paid" } }
            caller("read after the request") { readStep<String>("read", 1, boundTo = "order-1") { "found" } }
        }
        scope(leased = true) { durableStep<String>("after", 1, boundTo = "order-1") { "paid" } }
    }

    @Test
    fun `two branches of a run scope that write their steps in turn`() = pinned("scope-branches") {
        scope(leased = true) {
            coroutineScope {
                val first = CompletableDeferred<Unit>()
                val second = CompletableDeferred<Unit>()
                val a = async { durableStep<String>("a", 1, boundTo = "order-1") { first.complete(Unit); second.await(); "paid a" } }
                first.await()
                val b = async { readStep<String>("b", 1, boundTo = "order-1") { "found b" } }
                caller("branch b") { b.await() }
                caller("the step of branch a") { durableStep<String>("a", 1, boundTo = "order-1") { "paid twice" } }
                second.complete(Unit)
                caller("branch a") { a.await() }
            }
        }
    }

    private val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val measured = Regex("\"(durationMs|delayMs)\":\\d+")
    private val instant = Regex("(?!2020-)\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z")

    /** What [scenario] stored, call by call and then as the storage holds it, before the random parts are replaced. */
    private suspend fun written(scenario: suspend Stage.() -> Unit): String {
        val clock = PinnedClock()
        val storage = open(clock)
        val store = LoggedStore(storage.store)
        Stage(store, clock, storage.endLeases).scenario()
        val calls = store.lines.filter { withCalls || it.startsWith("#") }
        val lines = calls + "" + storage.content(store.runs.toSet(), store.totals.toSet())
        return store.configurations.foldIndexed(lines.joinToString("\n", postfix = "\n")) { index, text, hash ->
            text.replace(hash, "<configuration ${index + 1}>")
        }.replace(measured) { "\"${it.groupValues[1]}\":<measured>" }.replace(instant, TIME)
    }

    private fun idsIn(text: String): Set<String> = uuid.findAll(text).mapTo(LinkedHashSet()) { it.value }

    /** [text] with each id that is not one of [same], those every run of the scenario makes, replaced by its number. */
    private fun masked(text: String, same: Set<String>): String {
        val numbers = (idsIn(text) - same).withIndex().associate { (index, id) -> id to "<id ${index + 1}>" }
        return text.replace(uuid) { numbers[it.value] ?: it.value }
    }

    @Test
    fun `a run scope of a store, without an agent`() = pinned("store-scope-steps") {
        val shipped: suspend StoreRunScope.() -> Any? = {
            durableStep<String>("charge", 1, boundTo = "order-1") { "charged" }
            readStep<PinnedLookup>("found", 1, boundTo = "Oslo") { PinnedLookup("Oslo") }
            caller("other input") { durableStep<String>("charge", 1, boundTo = "order-2") { "charged again" } }
            caller("failing step") { durableStep<String>("ship", 1, boundTo = "order-1") { throw IOException("reset") } }
        }
        caller("scope of the store") { store.runScope("s1", block = shipped) }
        caller("reconcile") { store.reconcileCompleted("s1", StepKey("ship", 1), "shipped by hand") }
        caller("scope of the store") { store.runScope("s1", block = shipped) }
        caller("finish") { store.finishRun("s1") }
        caller("scope of the store") { store.runScope("s1", block = shipped) }
    }

    private suspend fun Stage.refundOnRecord(boundTo: String = "order-1", find: (suspend (String) -> String?)? = null, write: suspend (String) -> String) =
        caller("recorded write") { store.recordedWrite("w1", "refund", boundTo, find = find, block = write) }

    @Test
    fun `a recorded write that is done, read back and refused for other content`() = pinned("recorded-write-done") {
        refundOnRecord { "refunded under $it" }
        refundOnRecord { "refunded again under $it" }
        refundOnRecord(boundTo = "order-2") { "refunded again under $it" }
    }

    @Test
    fun `a recorded write that says nothing took effect and is tried again`() = pinned("recorded-write-tried-again") {
        refundOnRecord { throw ToolException("refund", "The bank is closed.") }
        refundOnRecord { "refunded under $it" }
    }

    @Test
    fun `a recorded write whose outcome is unknown until it is found`() = pinned("recorded-write-unknown") {
        refundOnRecord { throw IOException("reset") }
        refundOnRecord(find = { null }) { "refunded again under $it" }
        refundOnRecord(find = { throw IOException("the bank is down") }) { "refunded again under $it" }
        refundOnRecord(find = { "found $it" }) { "refunded again under $it" }
        refundOnRecord { "refunded again under $it" }
    }

    @Test
    fun `a recorded write that a person settles as not made`() = pinned("recorded-write-reconciled-failed") {
        refundOnRecord { throw IOException("reset") }
        caller("reconcile") { store.reconcileFailed("w1", StepKey("refund", 1), "Nothing was refunded.") }
        refundOnRecord { "refunded under $it" }
    }

    private fun pinned(name: String, scenario: suspend Stage.() -> Unit) = runBlocking {
        val first = written(scenario)
        val second = written(scenario)
        val same = idsIn(first) intersect idsIn(second)
        val actual = masked(first, same)
        assertEquals(actual, masked(second, same), "two runs of '$name' stored different bytes, so it cannot be pinned")
        val kept = StoredBytesContract::class.java.getResource("/stored-bytes/$name.txt")?.readText()
        if (kept == actual) return@runBlocking
        val found = File("build/stored-bytes/$name.txt").apply { parentFile.mkdirs(); writeText(actual) }
        if (kept == null) fail<Unit>("There is no stored-bytes/$name.txt to compare with; what was stored is in $found.")
        assertEquals(kept, actual, "'$name' stored other bytes than stored-bytes/$name.txt; what was stored is in $found.")
    }
}
