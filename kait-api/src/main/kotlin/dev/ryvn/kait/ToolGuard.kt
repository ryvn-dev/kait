package dev.ryvn.kait

/** Allow or deny decision from a tool allow check or restriction. */
public sealed interface ToolDecision {
    /** The call may execute. */
    public data object Allow : ToolDecision

    /** The call must not execute, with a reason shown to the model. A plain class, so a field can be added later. */
    public class Deny(
        /** Why the call was denied; the model sees it in the tool error. */
        public val reason: String,
    ) : ToolDecision {
        override fun equals(other: Any?): Boolean = other is Deny && reason == other.reason

        override fun hashCode(): Int = reason.hashCode()

        override fun toString(): String = "Deny(reason=$reason)"
    }
}

/** Experimental: an agent-wide veto check registered with [AgentBuilder.restrictTools]; it runs only on calls that go through the agent. */
@ExperimentalKaitApi
public class ToolRestriction<C> internal constructor(
    /** Unique name of this restriction. */
    public val name: String,
    /** Decides each tool call after the tool's own allow check. */
    public val restrict: suspend (ToolCallRequest, C) -> ToolDecision,
)
