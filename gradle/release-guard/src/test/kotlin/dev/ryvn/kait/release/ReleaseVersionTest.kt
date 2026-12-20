package dev.ryvn.kait.release

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseVersionTest {
    private fun v(text: String) = assertNotNull(ReleaseVersion.parse(text), text)

    @Test
    fun preReleasesOrderBeforeTheirRelease() {
        val ordered = listOf(
            "0.1.0-alpha.1",
            "0.1.0-alpha.2",
            "0.1.0-alpha.10",
            "0.1.0-beta.1",
            "0.1.0-rc.1",
            "0.1.0",
            "0.1.1",
            "0.2.0-alpha.1",
            "0.2.0",
            "1.0.0-alpha.1",
            "1.0.0",
            "10.0.0",
        ).map(::v)
        ordered.zipWithNext().forEach { (lower, higher) ->
            assertTrue(lower < higher, "$lower < $higher")
            assertTrue(higher > lower, "$higher > $lower")
        }
        assertEquals(ordered, ordered.shuffled(java.util.Random(7)).sorted())
    }

    @Test
    fun numericIdentifiersSortBelowAlphanumericOnes() {
        assertTrue(v("1.0.0-alpha") < v("1.0.0-alpha.1"))
        assertTrue(v("1.0.0-alpha.1") < v("1.0.0-alpha.beta"))
        assertTrue(v("1.0.0-1") < v("1.0.0-alpha"))
    }

    @Test
    fun equalVersionsCompareEqual() {
        assertEquals(0, v("0.1.0-alpha.1").compareTo(v("0.1.0-alpha.1")))
        assertEquals(v("0.1.0"), v("0.1.0"))
    }

    @Test
    fun malformedVersionsDoNotParse() {
        listOf("", "0.1", "v0.1.0", "0.1.0-", "01.0.0", "0.1.0-alpha.01", "0.1.0+build.1", "0.1.0-alpha..1").forEach {
            assertNull(ReleaseVersion.parse(it), it)
        }
    }
}
