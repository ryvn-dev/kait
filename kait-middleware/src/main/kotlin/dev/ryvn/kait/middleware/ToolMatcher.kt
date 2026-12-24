@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.Tool
import java.text.Normalizer
import kotlin.math.ln

/** Experimental: decides which tools a search of [toolSearchMiddleware] finds. Implement it to match by meaning, with an embedding model. */
@ExperimentalKaitApi
public fun interface ToolMatcher {
    /**
     * Returns the tools of [tools] that fit [query], the best first, and an empty list when none does. [toolSearchMiddleware]
     * shows the model the first ones. An exception makes the search an error result for the model, so throw one when the search
     * could not be made; a tool that is not in [tools] does the same (KAIT-E262). Calls can run at the same time.
     */
    public suspend fun match(query: String, tools: List<Tool>): List<Tool>

    /** Built-in matcher instances. */
    public companion object {
        /**
         * Matches the words of a query with those of a tool's name and description, without a model or an index. It ranks with
         * BM25 (k1 1.2, b 0.75), and a word of the name counts twice.
         *
         * `refundOrder` and `refund_order` have the words `refund` and `order`. Letter case, an English plural `s` and words such
         * as `the` make no difference. Text in Chinese, Japanese, Thai and other scripts without spaces matches by single
         * characters and neighbouring pairs. It knows no synonyms: `repay` does not find `refund_order`.
         */
        public val Keywords: ToolMatcher = ToolMatcher(::matchKeywords)
    }
}

private const val K1 = 1.2
private const val B = 0.75

private fun matchKeywords(query: String, tools: List<Tool>): List<Tool> {
    val wanted = words(query).toSet() - fillers
    val texts = tools.map { tool -> (words(tool.name) + words(tool.name) + words(tool.description)).groupingBy { it }.eachCount() }
    val averageLength = texts.sumOf { it.values.sum() }.toDouble() / maxOf(texts.size, 1)
    val rarity = wanted.associateWith { word ->
        val holding = texts.count { word in it }
        ln(1 + (texts.size - holding + 0.5) / (holding + 0.5))
    }
    fun score(text: Map<String, Int>): Double = rarity.entries.sumOf { (word, weight) ->
        val count = text[word] ?: 0
        weight * count * (K1 + 1) / (count + K1 * (1 - B + B * text.values.sum() / averageLength))
    }
    return tools.zip(texts.map(::score)).filter { (_, score) -> score > 0 }.sortedByDescending { (_, score) -> score }.map { (tool, _) -> tool }
}

/** English words that say nothing about a tool; without them a query for a tool that is not there would match nearly every one. */
private val fillers =
    "a an and are as at be by for from has i in is it its me my of on or that the this to was were will with".split(' ').toSet()

private const val NO_SPACES = """\p{IsHan}\p{IsHiragana}\p{IsKatakana}\p{IsThai}\p{IsLao}\p{IsKhmer}\p{IsMyanmar}"""
private val wordOrRun = Regex("""[$NO_SPACES]+|[\p{L}\p{M}\p{N}&&[^$NO_SPACES]]+""")
private val withoutSpaces = Regex("""[$NO_SPACES]+""")
private val innerCapital = Regex("""(?<=[\p{Ll}\p{N}])(?=\p{Lu})|(?<=\p{Lu})(?=\p{Lu}\p{Ll})""")

private fun words(text: String): List<String> =
    wordOrRun.findAll(Normalizer.normalize(text, Normalizer.Form.NFKC)).map { it.value }.flatMap { run ->
        if (withoutSpaces.matches(run)) return@flatMap characters(run)
        val parts = run.split(innerCapital)
        (if (parts.size > 1) parts + run else parts).map { singular(it.lowercase()) }
    }.toList()

private fun characters(run: String): List<String> {
    val each = run.codePoints().toArray().map { String(Character.toChars(it)) }
    return each + each.zipWithNext { first, second -> first + second }
}

private fun singular(word: String): String = when {
    word.length < 4 || word.endsWith("ss") || word.endsWith("us") -> word
    word.endsWith("ies") -> word.dropLast(3) + "y"
    word.endsWith("s") -> word.dropLast(1)
    else -> word
}
