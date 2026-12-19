package dev.ryvn.kait

/** Allow or deny decision from a tool allow check or restriction. */
public sealed interface ToolDecision {
    /** The call may execute. */
    public data object Allow : ToolDecision

    /** The call must not execute, with a reason shown to the model. */
    public data class Deny(public val reason: String) : ToolDecision
}

internal class ToolRestriction<C>(
    val name: String,
    val restrict: suspend (ToolCallRequest, C) -> ToolDecision,
)
