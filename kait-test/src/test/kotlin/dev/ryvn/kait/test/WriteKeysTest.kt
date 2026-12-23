@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.WriteRepeat
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class WriteKeysTest {
    @Serializable
    private class Refund(val order: String, val note: String = "")

    private class Clerk(val name: String, val session: String)

    private var handled = 0
    private val anna = Clerk("anna", session = "s1")

    private fun refundTool(allow: (Refund) -> ToolDecision = { ToolDecision.Allow }, key: (Refund, Clerk) -> String): Tool =
        ToolsBuilder<Clerk>().apply {
            writeTool<Refund>("refund", "Refund an order", allow = { refund, _ -> allow(refund) }, idempotencyKey = key) { _, _, _ ->
                handled++
                "refunded"
            }
        }.build().single()

    @Test
    fun `two requests for the same refund share a key, and no handler runs`() = runTest {
        assertSameWriteKey(
            refundTool { refund, clerk -> "refund:${clerk.name}:${refund.order}" },
            WriteRequest("""{"order":"7"}""", anna),
            WriteRequest("""{"order":"7","note":"customer called again"}""", Clerk("anna", session = "s2")),
        )

        assertEquals(0, handled)
    }

    @Test
    fun `a key that holds a part that may differ fails with both keys`() = runTest {
        val text = assertFailsWith<AssertionError> {
            assertSameWriteKey(
                refundTool { refund, clerk -> "refund:${clerk.session}:${refund.order}" },
                WriteRequest("""{"order":"7"}""", anna),
                WriteRequest("""{"order":"7"}""", Clerk("anna", session = "s2")),
            )
        }.message.orEmpty()

        assertTrue("\"refund:s1:7\"" in text && "\"refund:s2:7\"" in text && "refund" in text, text)
    }

    @Test
    fun `a tool that needs a person is compared without asking one`() = runTest {
        val tool = ToolsBuilder<Clerk>().apply {
            writeTool<Refund>(
                "refund",
                "Refund an order",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { refund, _ -> "refund:${refund.order}" },
                approval = requireApproval(
                    principal = { _, clerk -> clerk.name },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "1" },
                    approvers = { _, _ -> true },
                    expiresIn = 30.minutes,
                ),
            ) { _, _, _ -> "refunded" }
        }.build().single()

        assertSameWriteKey(tool, WriteRequest("""{"order":"7"}""", anna), WriteRequest("""{"order":"7","note":"again"}""", anna))
        assertFailsWith<AssertionError> { assertSameWriteKey(tool, WriteRequest("""{"order":"7"}""", anna), WriteRequest("""{"order":"8"}""", anna)) }
    }

    @Test
    fun `requests that cannot be compared fail and say why`() = runTest {
        val request = WriteRequest("""{"order":"7"}""", anna)
        val closed = assertFailsWith<AssertionError> {
            assertSameWriteKey(refundTool(allow = { ToolDecision.Deny("order 7 is closed") }) { refund, _ -> refund.order }, request, request)
        }.message.orEmpty()
        assertTrue("first request" in closed && "order 7 is closed" in closed, closed)

        val newWrite = ToolsBuilder<Clerk>().apply {
            writeTool<Refund>("refund", "Refund an order", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "refunded" }
        }.build().single()
        val keyless = assertFailsWith<AssertionError> { assertSameWriteKey(newWrite, request, request) }.message.orEmpty()
        assertTrue("WriteRepeat.NewWrite" in keyless && "idempotencyKey" in keyless, keyless)

        val read = ToolsBuilder<Clerk>().apply { readTool<Refund>("find", "Find a refund") { _ -> "none" } }.build().single()
        assertFailsWith<IllegalArgumentException> { assertSameWriteKey(read, request, request) }
        val text = assertFailsWith<IllegalArgumentException> { WriteRequest("order 7") }.message.orEmpty()
        assertTrue("order 7" in text && "Write an object" in text, text)
    }
}
