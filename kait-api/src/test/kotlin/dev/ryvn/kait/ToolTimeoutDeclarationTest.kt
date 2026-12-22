package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class TimedInput(val id: String)

@Serializable
private data class TimedOutput(val id: String)

/** Every form of `readTool` and `writeTool` takes a `timeout`, and one no handler could run under is refused. */
@OptIn(ExperimentalKaitApi::class)
class ToolTimeoutDeclarationTest {
    private val retry = ToolRetryPolicy.Transient(2, 1.milliseconds)

    private fun ToolsBuilder<String>.approved(): ToolApproval<TimedInput, String> = requireApproval(
        principal = { _, user -> user }, tenant = { _, _ -> "" }, domainVersion = { _, _ -> "1" },
        approvers = { _, _ -> true }, expiresIn = 1.hours,
    )

    private fun tools(block: ToolsBuilder<String>.() -> Unit): List<Tool> = ToolsBuilder<String>().apply(block).build()

    @Test
    fun `each readTool form carries its own timeout and the forms without one have none`() {
        val timed = tools {
            readTool<TimedInput>("a", "a", timeout = 5.seconds) { input -> input.id }
            readTool<TimedInput>("b", "b", timeout = 5.seconds) { input, context -> input.id + context }
            readTool<TimedInput>("c", "c", retry = retry, timeout = 5.seconds) { input -> input.id }
            readTool<TimedInput>("d", "d", allow = { _, _ -> ToolDecision.Allow }, retry = retry, timeout = 5.seconds) { input, _ -> input.id }
            readTool<TimedInput, TimedOutput>("e", "e", timeout = 5.seconds) { input -> TimedOutput(input.id) }
            readTool<TimedInput, TimedOutput>("f", "f", retry = retry, timeout = 5.seconds) { input, _ -> TimedOutput(input.id) }
            readTool("g", "g", timeout = 5.seconds) { -> "now" }
        }
        assertEquals(List(7) { 5.seconds }, timed.map { it.timeout })

        val untimed = tools {
            readTool<TimedInput>("a", "a") { input -> input.id }
            readTool<TimedInput>("b", "b") { "implicit" }
            readTool<TimedInput>("c", "c", retry = retry) { "implicit" }
            readTool<TimedInput>("d", "d", retry) { input -> input.id }
            readTool<TimedInput>("e", "e") { input, context -> input.id + context }
            readTool<TimedInput, TimedOutput>("f", "f") { input -> TimedOutput(input.id) }
            readTool("g", "g") { -> "now" }
        }
        assertEquals(List<Duration?>(7) { null }, untimed.map { it.timeout })
    }

    @Test
    fun `each writeTool form carries its own timeout`() {
        val timed = tools {
            writeTool<TimedInput>(
                "a", "a", { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> input.id }, timeout = 5.seconds,
            ) { _, _, key -> key }
            writeTool<TimedInput>("b", "b", { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite, timeout = 5.seconds) { _, _, key ->
                key
            }
            writeTool<TimedInput>(
                "c", "c", { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> input.id },
                approval = approved(), timeout = 5.seconds,
            ) { _, _, key -> key }
            writeTool<TimedInput>(
                "d", "d", { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite,
                approval = approved(), timeout = 5.seconds,
            ) { _, _, key -> key }
        }
        assertEquals(List(4) { 5.seconds }, timed.map { it.timeout })
    }

    @Test
    fun `a timeout under 1 millisecond or over 24 hours is refused with KAIT-E216 naming the tool`() {
        for (bad in listOf(Duration.ZERO, (-1).seconds, 999.microseconds, 24.hours + 1.milliseconds, Duration.INFINITE)) {
            val read = assertFailsWith<KaitConfigurationException> {
                tools { readTool<TimedInput>("lookup", "Lookup", timeout = bad) { input -> input.id } }
            }
            assertEquals("KAIT-E216", read.code)
            assertTrue("'lookup'" in read.message.orEmpty() && "$bad" in read.message.orEmpty(), read.message)
            val write = assertFailsWith<KaitConfigurationException> {
                tools {
                    writeTool<TimedInput>("save", "Save", { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite, timeout = bad) {
                        _, _, key -> key
                    }
                }
            }
            assertEquals("KAIT-E216", write.code)
        }
        val edges = tools {
            readTool<TimedInput>("shortest", "Shortest", timeout = 1.milliseconds) { input -> input.id }
            readTool<TimedInput>("longest", "Longest", timeout = 24.hours) { input -> input.id }
        }
        assertEquals(listOf<Duration?>(1.milliseconds, 24.hours), edges.map { it.timeout })
    }
}
