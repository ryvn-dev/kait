package dev.ryvn.kait.openai

import dev.ryvn.kait.ExperimentalKaitApi

/**
 * Experimental: a reasoning effort sent as `reasoning_effort` (Chat Completions) or `reasoning.effort` (Responses),
 * for the [openAi] overload that takes it. The companion lists the values OpenAI documents; which of them a model
 * accepts depends on the model. [value] is sent as it is, so `ReasoningEffort("...")` passes a value the list lacks,
 * exactly as the `String` form of `reasoningEffort` does. Equality is by [value].
 */
@ExperimentalKaitApi
public class ReasoningEffort(
    /** The string sent to the server. */
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is ReasoningEffort && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "ReasoningEffort($value)"

    /** The values OpenAI documents for `reasoning_effort`. */
    public companion object {
        /** `none`: no reasoning, on models that allow it. */
        public val None: ReasoningEffort = ReasoningEffort("none")

        /** `minimal`. */
        public val Minimal: ReasoningEffort = ReasoningEffort("minimal")

        /** `low`. */
        public val Low: ReasoningEffort = ReasoningEffort("low")

        /** `medium`. */
        public val Medium: ReasoningEffort = ReasoningEffort("medium")

        /** `high`. */
        public val High: ReasoningEffort = ReasoningEffort("high")

        /** `xhigh`. */
        public val XHigh: ReasoningEffort = ReasoningEffort("xhigh")

        /** `max`. */
        public val Max: ReasoningEffort = ReasoningEffort("max")
    }
}
