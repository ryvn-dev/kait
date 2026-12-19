@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.durable

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.SimpleAgent
import kotlinx.serialization.Serializable

@Serializable
data class BookingConfirmation(val reference: String)

suspend fun bookOnce(
    agent: SimpleAgent,
    store: ExecutionStore,
    bookRoom: suspend () -> BookingConfirmation,
): BookingConfirmation {
    // region durable-step
    return agent.runScope(store, "booking-42") {
        durableStep<BookingConfirmation>("book-room", 1) {
            bookRoom()
        }
    }
    // endregion
}
