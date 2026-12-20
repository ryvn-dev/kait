package dev.ryvn.kait

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UsageSaturationTest {

    @Test
    fun `adding usages past Int MAX_VALUE saturates each count instead of wrapping negative`() {
        val sum = Usage(2_000_000_000, 1_500_000_000) + Usage(2_000_000_000, 1_500_000_000)
        assertEquals(Usage(Int.MAX_VALUE, Int.MAX_VALUE), sum)
        assertEquals(Usage(Int.MAX_VALUE, 1), Usage(Int.MAX_VALUE, 0) + Usage(1, 1))
        assertEquals(Usage(7, 9), Usage(3, 4) + Usage(4, 5))
    }

    @Test
    fun `totalTokens saturates at Int MAX_VALUE`() {
        assertEquals(Int.MAX_VALUE, Usage(1_200_000_000, 1_000_000_000).totalTokens)
        assertEquals(Int.MAX_VALUE, Usage(Int.MAX_VALUE, Int.MAX_VALUE).totalTokens)
        assertEquals(15, Usage(10, 5).totalTokens)
    }

    @Test
    fun `a step limit message reports saturated tokens, never a negative count`() {
        val message = MaxStepsExceededException(8, Usage(1_200_000_000, 1_000_000_000)).message!!
        assertTrue("${Int.MAX_VALUE} tokens used" in message, message)
    }
}
