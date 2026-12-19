package dev.ryvn.kait

/** Allow or deny decision from a tool allow check or restriction. */
public sealed interface ToolDecision {
    /** The call may execute. */
    public data object Allow : ToolDecision

    /** The call must not execute, with a reason shown to the model. */
    public data class Deny(public val reason: String) : ToolDecision
}

/** Experimental: an agent-wide veto check registered with [AgentBuilder.restrictTools]. */
@ExperimentalKaitApi
public class ToolRestriction<C> internal constructor(
    /** Unique name of this restriction. */
    public val name: String,
    /** Decides each tool call after the tool's own allow check. */
    public val restrict: suspend (ToolCallRequest, C) -> ToolDecision,
)
