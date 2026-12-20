@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@Serializable
private data class Quote(val amount: Int, val currency: String)

class StructuredOutputCheckTest {
    private val output = StructuredOutput(serializer<Quote>()) { quote ->
        if (quote.amount < 0) "amount must not be negative" else null
    }

    @Test
    fun `accepted reply carries the decoded value`() {
        val accepted = assertIs<StructuredCheck.Accepted<Quote>>(
            output.check("""Here: {"amount": 3, "currency": "EUR"}"""),
        )
        assertEquals(Quote(3, "EUR"), accepted.value)
        assertEquals("Quote", output.schemaName)
        assertEquals("object", output.schema["type"]?.toString()?.trim('"'))
    }

    @Test
    fun `two JSON objects are a parse failure without a cause`() {
        val reply = """{"amount": 1, "currency": "EUR"} {"amount": 2, "currency": "EUR"}"""
        val rejected = assertIs<StructuredCheck.Rejected>(output.check(reply))
        assertEquals(StructuredOutputFailure.Parse, rejected.kind)
        assertEquals(reply, rejected.rawReply)
        assertNull(rejected.cause)
    }

    @Test
    fun `missing field is a schema failure naming the field`() {
        val rejected = assertIs<StructuredCheck.Rejected>(output.check("""{"amount": 1}"""))
        assertEquals(StructuredOutputFailure.Schema, rejected.kind)
        assertEquals("currency", rejected.field)
        assertNotNull(rejected.cause)
    }

    @Test
    fun `validator error is a domain failure`() {
        val rejected = assertIs<StructuredCheck.Rejected>(
            output.check("""{"amount": -1, "currency": "EUR"}"""),
        )
        assertEquals(StructuredOutputFailure.Domain, rejected.kind)
        assertEquals("domain validation failed: amount must not be negative", rejected.error)
    }

    @Test
    fun `agent runs the same check through invokeStructuredOutput`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("""{"amount": -1, "currency": "EUR"}""", """{"amount": 5, "currency": "EUR"}""")
        }
        val result = agent.invokeStructuredOutput("quote", null, Unit, output)
        assertEquals(Quote(5, "EUR"), result.value)
    }
}
