package dev.ryvn.kait.rag

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextMatchingTest {
    @Test
    fun `a match is found where the original has it, whatever the folding did to the length`() {
        val text = "\uFB03 \u0130\u0130  \n\u00DF e\u0301 \uD83D\uDE00 Penalty"

        assertEquals(text.indexOf("Penalty"), FoldedText(text).firstMatch(listOf(foldedTerm("PENALTY"))))
        assertEquals(text.indexOf("e\u0301"), FoldedText(text).firstMatch(listOf(foldedTerm("\u00C9"))))
        assertNull(FoldedText(text).firstMatch(listOf("absent")))
        assertEquals("", foldedTerm(" \n\t"))
        assertEquals("two words", foldedTerm("  Two \n words "))
    }

    @Test
    fun `an excerpt starts at a word, has the match in it and keeps its budget`() {
        val text = "one two three four five six seven eight nine ten ".repeat(10) + "PENALTY of 5% " + "eleven twelve ".repeat(20)

        val excerpt = excerptOf(text, listOf("penalty"), 120)

        assertTrue("PENALTY of 5%" in excerpt && excerpt.length <= 120, excerpt)
        assertTrue(text.contains(" " + excerpt.removeSurrounding("\u2026")), excerpt)
        assertEquals("short text", excerptOf("short text", listOf("text"), 120))
        assertTrue(excerptOf(text, listOf("absent"), 120).startsWith("one two"))
        assertTrue("PENALTY" in excerptOf("x".repeat(500) + "PENALTY", listOf("penalty"), 40))
    }
}
