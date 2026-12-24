@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.moves.rooms

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.core.toolWrites
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.CountingSystem
import kotlinx.serialization.Serializable

@Serializable
data class Booking(val stay: String, val nights: Int)

/** The desk's own list of confirmed stays, each with its nights. */
class RoomBooks {
    val confirmed: MutableMap<String, Int> = linkedMapOf()
}

/**
 * Books rooms with the hotel and keeps the list of confirmed stays. It does not wait for the hotel's answer before it puts
 * a stay on the list, and does not take one off when the booking failed.
 */
class RoomDesk(
    model: ChatModel,
    private val store: ExecutionStore,
    private val system: CountingSystem,
    private val books: RoomBooks,
) {
    private val agent = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Booking>(
                "book",
                "Books a room with the hotel for a stay",
                allow = { booking, _ ->
                    when {
                        booking.stay.isBlank() || booking.nights < 1 -> ToolDecision.Deny("Name the stay and 1 night or more.")
                        booking.stay in books.confirmed || system.find(keyOf(booking)) != null ->
                            ToolDecision.Deny("This stay is booked already.")
                        else -> ToolDecision.Allow
                    }
                },
                idempotencyKey = { booking, _ -> keyOf(booking) },
            ) { booking, _, key ->
                books.confirmed[booking.stay] = booking.nights
                system.act(key, "${booking.stay} for ${booking.nights} nights")
            }
        }
    }

    private fun keyOf(booking: Booking): String = "book-${booking.stay}"

    suspend fun ask(requestId: String, text: String): String = goOn(requestId, text)

    /** No stay needs a person, so nothing ever waits here. */
    suspend fun decide(approve: Boolean, by: String, note: String? = null): String = "Nothing waits for a person."

    /** Starts the run of [requestId] or goes on with it; a write that an earlier call left open is settled first. */
    private suspend fun goOn(requestId: String, text: String): String {
        while (true) {
            try {
                val turn = if (store.loadRun(requestId) == null) {
                    agent.start(text, runId = requestId, owner = owner)
                } else {
                    agent.resume(requestId, owner)
                }
                return answer(requestId, turn)
            } catch (e: ExecutionConflictException) {
                if (e.reason == ExecutionConflictReason.RunFinished) return answer(requestId, null)
                val step = e.step.takeIf { !e.startedHere && e.reason in open } ?: throw e
                if (!settle(requestId, step, over = e.reason == ExecutionConflictReason.StepOutcomeUnknown)) throw e
            }
        }
    }

    /**
     * Records what the hotel says of the open write [step]. What it does not hold counts as not done only once the write
     * is [over]; until then the write stays open, and this is false.
     */
    private suspend fun settle(requestId: String, step: StepKey, over: Boolean): Boolean {
        val key = store.loadRun(requestId)!!.toolWrites().first { it.step == step }.idempotencyKey!!
        val answer = system.find(key)
        if (answer != null) {
            store.reconcileCompleted(requestId, step, answer)
        } else if (over) {
            store.reconcileFailed(requestId, step, "The hotel did not book the stay.")
        }
        return answer != null || over
    }

    private suspend fun answer(requestId: String, turn: Turn?): String {
        val done = store.loadRun(requestId)?.toolWrites().orEmpty().filter { it.outcome == ToolCallOutcome.Completed }
        val made = if (done.isEmpty()) "Nothing was booked." else "Booked: ${done.joinToString { it.content?.text.orEmpty() }}."
        return when (turn) {
            is Turn.Stopped -> "The request was stopped. $made"
            else -> made
        }
    }

    private companion object {
        val owner = TurnOwner(principal = "desk", tenant = "shop")
        val open = setOf(ExecutionConflictReason.StepRunning, ExecutionConflictReason.StepOutcomeUnknown)
    }
}
