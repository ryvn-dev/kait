package dev.ryvn.kait

/** The largest amount, maximum and total of a stored limit: every whole number up to it survives JSON and both databases. */
internal const val LARGEST_TOTAL: Long = 1L shl 53

/** The most characters of a limit's key, which every database's index takes. */
private const val LONGEST_KEY = 512

/**
 * Experimental: a limit on what a tool's calls come to over every run, in every process on one execution store. Declared
 * with `limitTotal(...)` and passed to `writeTool(..., limits = ...)`; only Kait creates it.
 */
@ExperimentalKaitApi
public class ToolLimit<Input, C> internal constructor(
    /** The most a total may come to, what started calls hold of it included. */
    public val max: Long,
    /** The reason of the limit, which stands after Kait's own text for the model and for an approver; null when it gives none. */
    public val because: String?,
    internal val keyOf: (Input, C) -> String,
    internal val amountOf: (Input, C) -> Long,
) {
    override fun toString(): String = "ToolLimit(max=$max, because=$because)"
}

/**
 * Experimental: what one call counts toward one limit of its tool. A runtime holds [amount] of the total [key] in the
 * start of the call's step, and refuses the call when the total would pass [max].
 */
@ExperimentalKaitApi
public class LimitClaim internal constructor(
    /** The limit's name in the agent manifest: `total:<tool>#1` for the first limit of the tool. */
    public val name: String,
    /** The total the call counts toward, as the limit's `key` returned it. */
    public val key: String,
    /** What the call counts: 1 or more. */
    public val amount: Long,
    /** The most the total may come to. */
    public val max: Long,
    /** The reason of the limit, which stands after Kait's own text of a refusal; null when it gives none. */
    public val because: String?,
) {
    override fun toString(): String = "LimitClaim(name=$name, amount=$amount, max=$max)"
}

/** Experimental: a stored total: what completed steps [used] of it, and what started steps without an end hold. */
@ExperimentalKaitApi
public class LimitTotal(
    /** What the calls that completed counted. */
    public val used: Long,
    /** What the calls that started and have no recorded end count until they have one. */
    public val held: Long,
) {
    override fun equals(other: Any?): Boolean = other is LimitTotal && used == other.used && held == other.held

    override fun hashCode(): Int = 31 * used.hashCode() + held.hashCode()

    override fun toString(): String = "LimitTotal(used=$used, held=$held)"
}

/** The name of limit [index], from 0, of tool [tool], in the manifest and in a step's intent. */
internal fun limitName(tool: String, index: Int): String = "total:$tool#${index + 1}"

@OptIn(ExperimentalKaitApi::class)
internal fun requireLimitMax(max: Long): Long = max.also {
    if (it !in 0..LARGEST_TOTAL) {
        throw KaitConfigurationException(
            "KAIT-E216",
            "limitTotal got max $it, which is not a whole number from 0 to $LARGEST_TOTAL (2^53), so the tool was not " +
                "declared. Pass the most the total may come to, in the unit amount counts in, such as cents.",
        )
    }
}

/**
 * What a call of [tool] with [input] counts toward its [limits]. A call that counts 0 counts nothing. An amount out of range is
 * a [ToolException], since it comes from the call's arguments; a key no store can keep is KAIT-E250.
 */
@OptIn(ExperimentalKaitApi::class)
internal fun <Input, C> claimsOf(tool: String, limits: List<ToolLimit<Input, C>>, input: Input, context: C): List<LimitClaim> {
    val claims = limits.mapIndexed { index, limit ->
        val name = limitName(tool, index)
        val key = limit.keyOf(input, context)
        val wrong = when {
            key.isBlank() -> "a blank key"
            key.length > LONGEST_KEY -> "a key of ${key.length} characters, over the $LONGEST_KEY a store keeps"
            '\u0000' in key -> "a key with a NUL character, which no store keeps"
            else -> null
        }
        if (wrong != null) throw badLimitKey(tool, "limit '$name' got $wrong")
        val amount = limit.amountOf(input, context)
        if (amount !in 0..LARGEST_TOTAL) {
            throw ToolException(
                tool,
                "Tool '$tool' was not run: the call counts $amount toward a limit, and a call counts a whole number from 0 to " +
                    "$LARGEST_TOTAL. Send an amount in that range.",
            )
        }
        LimitClaim(name, key, amount, limit.max, limit.because)
    }
    claims.groupBy { it.key }.values.firstOrNull { it.size > 1 }?.let { same ->
        throw badLimitKey(tool, "limits ${same.joinToString(" and ") { "'${it.name}'" }} got the same key, so the call would count twice")
    }
    return claims.filter { it.amount > 0 }
}

private fun badLimitKey(tool: String, what: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E250",
    "The call of tool '$tool' was not run: $what. Return from limitTotal's key a text of 1 to $LONGEST_KEY characters that names the " +
        "total alone: what is counted, for whom and in which period, such as \"refund-cents/customer-7/2026-12-24\".",
)

/** KAIT-E248: tool [tool] has a limit over every run and [path] has no step to count it in, so it did not run. */
@OptIn(ExperimentalKaitApi::class)
internal fun limitNeedsStep(tool: String, path: String): KaitConfigurationException = KaitConfigurationException(
    "KAIT-E248",
    "Tool '$tool' has a limit over every run (declared with limitTotal), and $path has no step to count it in, so it did " +
        "not run. Run the turn with agent.start(message, context, runId, conversationId, owner) and continue it with " +
        "agent.resume; in a run scope, call the tool with callAfterApproval.",
)
