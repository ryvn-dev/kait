package dev.ryvn.kait.middleware

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame

class GuardrailResultValueTest {
    @Test
    fun `a tripwire compares and prints by its reason`() {
        val base = GuardrailResult.Tripwire("pii")
        val same = GuardrailResult.Tripwire("pii")
        assertNotSame(base, same)
        assertEquals(base, same)
        assertEquals(base.hashCode(), same.hashCode())
        assertEquals("Tripwire(reason=pii)", base.toString())
        assertNotEquals(base, GuardrailResult.Tripwire("secret"))
        assertNotEquals<GuardrailResult>(base, GuardrailResult.Pass)
        assertFalse(base.equals(null))
        assertEquals("pii", base.reason)
    }
}
