package dev.ryvn.kait.docs.errors

import dev.ryvn.kait.MaxStepsExceededException
import dev.ryvn.kait.SimpleAgent

internal suspend fun askOrReport(agent: SimpleAgent): String {
    // region step-limit
    val writeTools = setOf("refund")
    val answer = try {
        agent.invoke("Refund order 7").text
    } catch (e: MaxStepsExceededException) {
        val writes = e.completedToolCalls.filter { it in writeTools }
        if (writes.isEmpty()) {
            "Stopped at the step limit. No write tool is named, so ask again once the cause is fixed."
        } else {
            "Stopped at the step limit after $writes. Ask the payment system what it did before you ask again."
        }
    }
    // endregion
    return answer
}
