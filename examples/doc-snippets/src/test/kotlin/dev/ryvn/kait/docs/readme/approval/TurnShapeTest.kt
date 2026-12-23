@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

class TurnShapeTest {
    @Test
    fun `the README start, decide and resume book once, after the manager approved`() = runBlocking {
        val bookings = mutableListOf<String>()
        val agent = createAgent<Staff> {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", 2) }),
                FakeStep.reply("Booked the Grand."),
            )
            executionStore = InMemoryExecutionStore()
            tools {
                writeTool<HotelBooking>(
                    "book_hotel",
                    "Books the hotel.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { booking, staff -> "book:${staff.user}:${booking.hotel}:${booking.nights}" },
                    approval = requireApproval(
                        principal = { _, staff -> staff.user },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "rate-card@7" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                ) { booking, _, key ->
                    bookings += key
                    "booked ${booking.hotel}"
                }
            }
        }

        assertEquals("Booked the Grand.", startDecideResume(agent, Staff("sam")))
        assertEquals(listOf("book:sam:Grand:2"), bookings)
    }
}
