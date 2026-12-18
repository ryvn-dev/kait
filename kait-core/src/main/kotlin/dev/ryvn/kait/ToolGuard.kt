package dev.ryvn.kait

public sealed interface ToolDecision {
    public data object Allow : ToolDecision

    public data class Deny(public val reason: String) : ToolDecision
}
