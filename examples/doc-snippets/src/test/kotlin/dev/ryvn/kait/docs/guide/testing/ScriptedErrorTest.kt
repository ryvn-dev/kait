package dev.ryvn.kait.docs.guide.testing

import dev.ryvn.kait.Message
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ScriptedErrorTest {
    @Test
    fun `an unavailable provider is asked again with the same message`() = runBlocking {
        val fake = FakeModel.ofSteps(
            FakeStep.error(ProviderException(503, "unavailable")),
            FakeStep.reply("Hello."),
        )
        val agent = createAgent { model = fake }

        assertEquals("Hello.", agent.invoke("Hi").text)

        val asked = fake.requests.map { request -> request.messages.filterIsInstance<Message.User>().last().text }
        assertEquals(listOf("Hi", "Hi"), asked)
    }

    @Test
    fun `a request the provider rejects fails the call`() = runBlocking {
        val fake = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))
        val agent = createAgent { model = fake }

        val error = assertFailsWith<ProviderException> { agent.invoke("Hi") }

        assertEquals(400, error.statusCode)
        assertEquals(1, fake.requests.size)
    }
}
