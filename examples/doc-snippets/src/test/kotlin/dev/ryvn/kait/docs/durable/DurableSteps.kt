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
import dev.ryvn.kait.runScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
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
    val longestStep = Duration.ofMinutes(15) // longer than any booking takes, retries included
    val step = StepKey("book-room", 1)
    val stored = store.loadRun("booking-42") ?: return
    val started = stored.stepRecord(step) as? StepRecord.Started ?: return
    val startedAt = started.startedAt ?: return // no start time: reconcile only once you know the owner is gone
    if (Duration.between(startedAt, clock.instant()) > longestStep) {
        val confirmation = findBooking() // ask the hotel, by your own idempotency key
        if (confirmation != null) {
            store.completeStep(
                "booking-42", step,
                buildJsonObject {
                    put("v", 1)
                    put("result", Json.encodeToJsonElement(confirmation))
                },
                stored.run.version,
            )
        } else {
            store.failStep(
                "booking-42", step,
                buildJsonObject {
                    put("v", 1)
                    put("type", "NotBooked")
                    put("message", "the hotel has no booking for this request")
                },
                stored.run.version,
            )
        }
    }
    // endregion
}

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
