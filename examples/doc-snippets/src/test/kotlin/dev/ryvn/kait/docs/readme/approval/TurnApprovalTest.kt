@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class TurnApprovalTest {
    @Test
    fun `the README turn pauses for the manager and books once approved`() = runBlocking {
        val model = FakeModel(
            listOf(
                FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", 2) }),
                FakeStep.reply("Booked the Grand."),
            ),
        )

        assertEquals("Booked the Grand.", bookAfterApproval(model, Staff("sam")))
        val told = model.requests.last().messages.last()
        assertEquals("booked Grand for 2 nights (book:sam:Grand)", (told as dev.ryvn.kait.Message.ToolOutput).text)
    }

    @Test
    fun `the conditional approval of the page pauses for a long stay only`() = runBlocking {
        fun booking(nights: Int) = FakeModel(
            listOf(
                FakeStep.toolCall("book_hotel", buildJsonObject { put("hotel", "Grand"); put("nights", nights) }),
                FakeStep.reply("Booked the Grand."),
            ),
        )
        val store = InMemoryExecutionStore()
        val owner = TurnOwner(principal = "sam", tenant = "acme")

        val short = longStaysNeedAManager(booking(2), store).start("Book it", Staff("sam"), "short", owner = owner)
        val long = longStaysNeedAManager(booking(7), store).start("Book it", Staff("sam"), "long", owner = owner)

        assertIs<Turn.Completed>(short)
        assertIs<Turn.AwaitingApproval>(long)
        Unit
    }
}
