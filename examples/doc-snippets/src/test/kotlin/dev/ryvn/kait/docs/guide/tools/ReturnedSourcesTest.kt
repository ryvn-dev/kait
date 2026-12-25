package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class ReturnedSourcesTest {
    @Test
    fun `the application gets the sources of every page, and the model is told how to read on`() = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search_notes", """{"words":"office"}"""),
            FakeStep.toolCall("search_notes", """{"words":"office","skip":20}"""),
            FakeStep.reply("We move in May."),
        )
        val agent = noteAgent(model) { words, skip ->
            FoundNotes("$words from $skip", listOf(NoteSource("Minutes", page = skip + 1)), hasMore = skip == 0)
        }

        val result = agent.invoke("What did we decide about the office?")

        assertEquals(listOf(NoteSource("Minutes", 1), NoteSource("Minutes", 21)), returnedSources(result))
        assertEquals(
            listOf(
                "office from 0\n\n[This result is not whole: more follows. Before you answer, call 'search_notes' yourself with {\"words\":\"office\",\"skip\":20} to read on.]",
                "office from 20",
            ),
            model.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text },
        )
    }
}
