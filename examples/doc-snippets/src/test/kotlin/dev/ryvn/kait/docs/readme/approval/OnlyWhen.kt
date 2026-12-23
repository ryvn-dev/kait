@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import kotlin.time.Duration.Companion.minutes

fun longStaysNeedAManager(chatModel: ChatModel, store: ExecutionStore): Agent<Staff> = createAgent<Staff> {
    model = chatModel
    executionStore = store
    tools {
        writeTool<HotelBooking>(
            "book_hotel",
            "Books the hotel.",
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = { booking, staff -> "book:${staff.user}:${booking.hotel}:${booking.nights}" },
            // region only-when
            approval = requireApproval(
                principal = { _, staff -> staff.user },
                tenant = { _, _ -> "acme" },
                domainVersion = { _, _ -> "rate-card@7" },
                approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                expiresIn = 30.minutes,
                onlyWhen = { booking, _ -> booking.nights > 3 },
            ),
            // endregion
        ) { booking, _, key -> "booked ${booking.hotel} for ${booking.nights} nights ($key)" }
    }
}
