@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.core.finishRun
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.manifest
import dev.ryvn.kait.runScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.time.Clock
import java.time.Duration

@Serializable
data class BookingConfirmation(val reference: String)

@Serializable
data class RoomRequest(val hotel: String, val room: String, val night: String)

suspend fun bookOnce(
    agent: SimpleAgent,
    store: ExecutionStore,
    request: RoomRequest,
    bookRoom: suspend () -> BookingConfirmation,
): BookingConfirmation {
    // region durable-step
    return agent.runScope(store, "booking-42") {
        durableStep<BookingConfirmation>("book-room", 1, boundTo = Json.encodeToJsonElement(request)) {
            bookRoom()
        }
    }
    // endregion
}

suspend fun bookWithRetry(
    agent: SimpleAgent,
    store: ExecutionStore,
    request: RoomRequest,
    bookRoom: suspend (idempotencyKey: String) -> BookingConfirmation,
): BookingConfirmation {
    // region step-retry
    return agent.runScope(store, "booking-42") {
        durableStep<BookingConfirmation>(
            "book-room", 1, boundTo = Json.encodeToJsonElement(request), retry = ToolRetryPolicy.Transient(),
        ) {
            bookRoom("booking-42") // the same idempotency key on every attempt
        }
    }
    // endregion
}

suspend fun reconcileBooking(
    store: ExecutionStore,
    clock: Clock,
    findBooking: suspend () -> BookingConfirmation?,
) {
    // region reconcile
    val longestStep = Duration.ofMinutes(15) // longer than any booking takes, retries and a late arrival included
    val step = StepKey("book-room", 1)
    val stored = store.loadRun("booking-42") ?: return
    val started = stored.stepRecord(step) as? StepRecord.Started ?: return
    val startedAt = started.startedAt ?: return // no start time: reconcile only once you know the owner is gone
    if (Duration.between(startedAt, clock.instant()) > longestStep) {
        val confirmation = findBooking() // ask the hotel, by your own idempotency key
        if (confirmation != null) {
            store.reconcileCompleted("booking-42", step, confirmation)
        } else {
            store.reconcileFailed("booking-42", step, "the hotel has no booking for this request")
        }
    }
    // endregion
}

suspend fun draftOnce(agent: SimpleAgent, store: ExecutionStore, draft: suspend () -> String): String =
    agent.runScope(store, "report-7") {
        durableStep<String>("draft-summary", 1, boundTo = "report-7") { draft() }
    }

suspend fun draftAgain(agent: SimpleAgent, store: ExecutionStore, draft: suspend () -> String): String {
    // region repeat-no-effect
    store.reconcileFailed("report-7", StepKey("draft-summary", 1), "no outside effect: the block only asks a model")
    return agent.runScope(store, "report-7") {
        durableStep<String>("draft-summary", 2, boundTo = "report-7") { draft() }
    }
    // endregion
}

suspend fun sendLetter(agent: SimpleAgent, store: ExecutionStore, send: suspend (key: String, text: String) -> String): String =
    // region read-step
    agent.runScope(store, "letter-7") {
        val draft = readStep<String>("draft", 1, boundTo = "customer-7") {
            agent.invoke("Write the renewal letter for customer 7.").text
        }
        durableStep<String>("send", 1, boundTo = draft) { send("letter-7", draft) }
    }
    // endregion

suspend fun finishBooking(store: ExecutionStore, runId: String) {
    // region finish-run
    store.finishRun(runId)
    // endregion
}

suspend fun showRecord(store: RunRecords) {
    // region run-record
    println(store.runRecord("order-7"))
    // endregion
}

suspend fun showConfigurations(store: RunRecords, agent: SimpleAgent) {
    // region run-configurations
    val used = store.runConfigurations("order-7")
    if (used.size > 1) println("order-7 worked under ${used.size} configurations")
    if (used.lastOrNull() != agent.manifest()) println("the agent has changed since")
    // endregion
}

fun showWhatIsOpen(agent: SimpleAgent) {
    // region not-established
    for (row in agent.manifest().getValue("notEstablished").jsonArray) {
        println("${row.jsonObject["where"]}: ${row.jsonObject["says"]}")
    }
    // endregion
}
