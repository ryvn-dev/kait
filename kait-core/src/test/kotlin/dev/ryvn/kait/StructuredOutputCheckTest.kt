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

@Serializable
private data class OrderLine(val sku: String, val qty: Int)

@Serializable
private data class Order(val id: Int, val lines: List<OrderLine>)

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

    private fun accepted(reply: String): Quote =
        assertIs<StructuredCheck.Accepted<Quote>>(output.check(reply), reply).value

    private fun rejected(reply: String): StructuredCheck.Rejected =
        assertIs<StructuredCheck.Rejected>(output.check(reply), reply)

    @Test
    fun `a prose brace group before the object is skipped`() {
        assertEquals(Quote(3, "EUR"), accepted("""Here is {amount, currency} filled in: {"amount": 3, "currency": "EUR"}"""))
    }

    @Test
    fun `a fenced block after a prose brace group decodes`() {
        val reply = "Shape {amount, currency}:\n```json\n{\"amount\": 3, \"currency\": \"EUR\"}\n```\n"
        assertEquals(Quote(3, "EUR"), accepted(reply))
    }

    @Test
    fun `an object of another shape before the answer is skipped`() {
        assertEquals(Quote(3, "EUR"), accepted("""Schema {"type": "object"} answer {"amount": 3, "currency": "EUR"}"""))
    }

    @Test
    fun `nested objects and arrays after a nested prose group decode`() {
        val order = StructuredOutput(serializer<Order>())
        val reply = """Shape {id, lines: [{sku, qty}]}, see [1, 2]: {"id": 1, "lines": [{"sku": "a", "qty": 2}, {"sku": "b", "qty": 1}]}"""
        val value = assertIs<StructuredCheck.Accepted<Order>>(order.check(reply)).value
        assertEquals(Order(1, listOf(OrderLine("a", 2), OrderLine("b", 1))), value)
    }

    @Test
    fun `braces inside strings do not split groups`() {
        assertEquals(
            Quote(3, "{EUR}"),
            accepted("""Note {see "}" here} then {"amount": 3, "currency": "{EUR}"} done"""),
        )
    }

    @Test
    fun `the decoded object still goes through the validator`() {
        val rejected = rejected("""Shape {amount, currency}: {"amount": -1, "currency": "EUR"}""")
        assertEquals(StructuredOutputFailure.Domain, rejected.kind)
    }

    @Test
    fun `a parseable object after the decoded one is still several objects`() {
        val rejected = rejected("""Schema {"type": "object"} answer {"amount": 3, "currency": "EUR"} or {"other": 1}""")
        assertEquals(StructuredOutputFailure.Parse, rejected.kind)
        assertEquals("several JSON objects in the reply; reply with one JSON object", rejected.error)
    }

    @Test
    fun `a single object that does not decode reports its schema error past a prose group`() {
        val rejected = rejected("""Shape {amount, currency}: {"amount": "x", "currency": "EUR"}""")
        assertEquals(StructuredOutputFailure.Schema, rejected.kind)
        assertEquals("amount", rejected.field)
    }

    @Test
    fun `two objects that do not decode are several objects`() {
        val rejected = rejected("""{"a": 1} and {"b": 2}""")
        assertEquals("several JSON objects in the reply; reply with one JSON object", rejected.error)
    }

    @Test
    fun `a lone prose group is a parse failure`() {
        val rejected = rejected("""Shape {amount, currency} only""")
        assertEquals(StructuredOutputFailure.Parse, rejected.kind)
        assertNotNull(rejected.cause)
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
