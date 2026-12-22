package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLog
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class RetryLogSkuInput(val sku: String)

class RetryLoggingTest {
    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private fun kaitLines(): List<CapturedLog> = CapturedLogs.from("dev.ryvn.kait")

    private fun assertNoPayload(lines: List<CapturedLog>, vararg secrets: String) {
        for (line in lines) {
            val written = line.message + " " + line.keyValues
            for (secret in secrets) assertFalse(secret in written, "log line carries a payload: $line")
        }
    }

    @Test
    fun `a model call retry logs at DEBUG and running out of retries at WARN, with the run id and code`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.error(ProviderException(503, "upstream busy")),
                FakeStep.error(ProviderException(503, "upstream busy")),
            )
            maxRetries = 1
        }

        assertFailsWith<ProviderException> { agent.invoke("my secret question") }

        val lines = kaitLines()
        val retries = lines.filter { it.level == Level.DEBUG && it.keyValues["attempt"] != null }
        assertEquals(1, retries.size, lines.toString())
        assertEquals("KAIT-E301", retries.single().keyValues["code"])
        val exhausted = lines.filter { it.level == Level.WARN }
        assertEquals(1, exhausted.size, lines.toString())
        assertEquals("KAIT-E301", exhausted.single().keyValues["code"])
        assertEquals(2, exhausted.single().keyValues["attempts"])
        assertTrue(exhausted.single().throwable is ProviderException)
        val runIds = (retries + exhausted).map { it.keyValues["runId"] as String }.toSet()
        assertEquals(1, runIds.size, lines.toString())
        assertTrue(runIds.single().isNotBlank())
        assertNoPayload(lines, "my secret question")
    }

    @OptIn(ExperimentalKaitApi::class)
    @Test
    fun `the lines of a failed model call name the provider's request id, given up after its retries or not retried`() = runTest {
        val exhausted = createAgent {
            model = FakeModel { throw providerFailure(503, "busy", null, requestId = "req_7") }
            maxRetries = 1
        }
        assertFailsWith<ProviderException> { exhausted.invoke("hello") }
        assertEquals(listOf(Level.DEBUG to "req_7", Level.WARN to "req_7"), kaitLines().map { it.level to it.keyValues["requestId"] })

        CapturedLogs.clear()
        val skipped = createAgent { model = FakeModel { throw providerFailure(503, "busy", 61.seconds, requestId = "req_8") } }
        assertFailsWith<ProviderException> { skipped.invoke("hello") }
        assertEquals(listOf(Level.WARN to "req_8"), kaitLines().map { it.level to it.keyValues["requestId"] })
    }

    @Test
    fun `a model call that succeeds on a retry logs no warning`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(null, "connection reset")), FakeStep.reply("done"))
            maxRetries = 2
        }

        assertEquals("done", agent.invoke("hello").text)

        val lines = kaitLines()
        assertEquals(listOf(Level.DEBUG), lines.map { it.level }, lines.toString())
    }

    @Test
    fun `a tool retry logs at DEBUG and running out of attempts at WARN, never the arguments`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("lookup", buildJsonObject { put("sku", "sku-secret-42") }),
                FakeStep.reply("done"),
            )
            tools {
                readTool<RetryLogSkuInput>("lookup", "Looks up a SKU", ToolRetryPolicy.Transient(3, 1.milliseconds)) {
                    throw IllegalStateException("inventory host db-7 down")
                }
            }
        }

        agent.invoke("look it up")

        val lines = kaitLines().filter { it.keyValues["tool"] == "lookup" }
        val retries = lines.filter { it.level == Level.DEBUG && it.keyValues["attempt"] != null }
        assertEquals(listOf(1, 2), retries.map { it.keyValues["attempt"] }, lines.toString())
        val exhausted = lines.filter { it.level == Level.WARN && it.keyValues["attempts"] != null }
        assertEquals(1, exhausted.size, lines.toString())
        assertEquals(3, exhausted.single().keyValues["attempts"])
        assertTrue(exhausted.single().throwable is IllegalStateException)
        assertNoPayload(kaitLines(), "sku-secret-42", "look it up")
    }
}
