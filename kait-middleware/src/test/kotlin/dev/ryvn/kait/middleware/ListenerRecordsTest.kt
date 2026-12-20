package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.Usage
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class ListenerRecordsTest {
    private val failure = IllegalStateException("boom")

    @Test
    fun `ModelCallRecord compares by value over every field`() {
        fun record(
            runId: String = "run-1",
            step: Int = 1,
            duration: Duration = 5.milliseconds,
            usage: Usage? = Usage(1, 2),
            finishReason: FinishReason? = FinishReason.Stop,
            toolCallCount: Int = 0,
            error: Throwable? = failure,
            attempts: Int = 1,
        ) = ModelCallRecord(runId, step, duration, usage, finishReason, toolCallCount, error, attempts)
        assertValueContract(
            record(),
            same = record(),
            variants = mapOf(
                "runId" to record(runId = "run-2"),
                "step" to record(step = 2),
                "duration" to record(duration = 6.milliseconds),
                "usage" to record(usage = null),
                "finishReason" to record(finishReason = null),
                "toolCallCount" to record(toolCallCount = 1),
                "error" to record(error = null),
                "attempts" to record(attempts = 2),
            ),
        )
    }

    @Test
    fun `ToolCallRecord compares by value over every field`() {
        fun record(
            runId: String = "run-1",
            name: String = "lookup",
            toolCallId: String = "call_1",
            duration: Duration = 5.milliseconds,
            isError: Boolean = true,
            outcome: ToolCallOutcome = ToolCallOutcome.Failed,
            error: Throwable? = failure,
        ) = ToolCallRecord(runId, name, toolCallId, duration, isError, outcome, error)
        assertValueContract(
            record(),
            same = record(),
            variants = mapOf(
                "runId" to record(runId = "run-2"),
                "name" to record(name = "other"),
                "toolCallId" to record(toolCallId = "call_2"),
                "duration" to record(duration = 6.milliseconds),
                "isError" to record(isError = false),
                "outcome" to record(outcome = ToolCallOutcome.Unknown),
                "error" to record(error = null),
            ),
        )
    }

    @Test
    fun `RunSummary compares by value over every field`() {
        fun completed() = RunEnd.Completed(AgentResult("done", emptyList(), Usage(1, 2), FinishReason.Stop))
        val base = RunSummary("run-1", 1, Usage(1, 2), completed())
        assertValueContract(
            base,
            same = RunSummary("run-1", 1, Usage(1, 2), completed()),
            variants = mapOf(
                "runId" to RunSummary("run-2", 1, Usage(1, 2), completed()),
                "steps" to RunSummary("run-1", 2, Usage(1, 2), completed()),
                "usage" to RunSummary("run-1", 1, Usage(3, 4), completed()),
                "end" to RunSummary("run-1", 1, Usage(1, 2), RunEnd.Failed(failure)),
            ),
        )
    }
}
