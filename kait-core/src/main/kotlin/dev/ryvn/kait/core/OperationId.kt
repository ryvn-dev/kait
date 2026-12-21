@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.core

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey

/**
 * The identity of one tool operation and its [encoded] form, the operation id and, under WriteRepeat.NewWrite, the write's
 * idempotency key. Fields are joined by ':', a step id is followed by '@' and its version, and every text part has
 * '%', ':' and '@' percent-encoded, so no part contains a separator and two identities never share an encoding. A part
 * without those characters is written as it is, as in 0.1.0-alpha.1.
 */
internal sealed class OperationId {
    abstract val encoded: String

    /** Call [index] of model step [step] in run [runId]: `runId:step:index`, or `runId:<id>@<version>:step:index` inside [durableStep]. */
    data class ToolCall(val runId: String, val step: Int, val index: Int, val durableStep: StepKey? = null) : OperationId() {
        override val encoded: String =
            if (durableStep == null) "${part(runId)}:$step:$index" else "${part(runId)}:${part(durableStep)}:$step:$index"
    }

    /** The call of approval step [step] in run [runId]: `runId:<id>@<version>`. */
    data class ApprovalCall(val runId: String, val step: StepKey) : OperationId() {
        override val encoded: String = "${part(runId)}:${part(step)}"
    }

    /** A request with no operation id, such as one built outside a run: `runId:callId`. */
    data class ByCallId(val runId: String, val callId: String) : OperationId() {
        override val encoded: String = "${part(runId)}:${part(callId)}"
    }

    companion object {
        fun part(text: String): String =
            if (text.none { it == '%' || it == ':' || it == '@' }) {
                text
            } else {
                text.replace("%", "%25").replace(":", "%3A").replace("@", "%40")
            }

        fun part(step: StepKey): String = "${part(step.id)}@${step.version}"
    }
}

/** The encoded [OperationId.ToolCall] of call [index] of model step [step] in run [runId]. */
internal fun operationIdFor(runId: String, step: Int, index: Int): String = OperationId.ToolCall(runId, step, index).encoded
