@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.approval

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
