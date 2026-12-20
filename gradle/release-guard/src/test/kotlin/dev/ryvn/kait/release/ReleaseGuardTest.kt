package dev.ryvn.kait.release

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseGuardTest {
    private val head = "9b4e4c29ec3c5b5db9c92f5e2f346a147add30fe"

    private fun state(
        version: String = "0.1.0-alpha.2",
        uncommitted: List<String> = emptyList(),
        originMain: String? = head,
        tags: List<String> = listOf("v0.1.0-alpha.1"),
    ) = RepositoryState(version, uncommitted, head, originMain, tags)

    @Test
    fun aCleanTreeOnOriginMainWithANewerVersionEndsWithTheTagCommand() {
        val report = guard(state())
        assertTrue(report.passed, report.lines.joinToString("\n"))
        assertEquals("git tag v0.1.0-alpha.2 $head", report.lines.last())
    }

    @Test
    fun theFirstReleasePassesWithNoTags() {
        val report = guard(state(version = "0.1.0-alpha.1", tags = emptyList()))
        assertTrue(report.passed, report.lines.joinToString("\n"))
        assertEquals("git tag v0.1.0-alpha.1 $head", report.lines.last())
    }

    @Test
    fun aDirtyTreeStops() {
        val report = guard(state(uncommitted = listOf("M build.gradle.kts")))
        assertFalse(report.passed)
        assertTrue(report.lines.any { it.startsWith("[stop]") && "M build.gradle.kts" in it })
        assertFalse(report.lines.any { it.startsWith("git tag") })
    }

    @Test
    fun aHeadThatIsNotOriginMainStops() {
        assertFalse(guard(state(originMain = "0".repeat(40))).passed)
        assertFalse(guard(state(originMain = null)).passed)
    }

    @Test
    fun aVersionThatIsNotNewerThanTheLatestTagStops() {
        assertFalse(guard(state(version = "0.1.0-alpha.1")).passed)
        assertFalse(guard(state(version = "0.1.0-alpha.2", tags = listOf("v0.1.0-alpha.1", "v0.1.0-beta.1"))).passed)
        assertFalse(guard(state(version = "0.1.0-beta.1", tags = listOf("v0.1.0"))).passed)
        assertTrue(guard(state(version = "0.1.0", tags = listOf("v0.1.0-beta.1", "v0.1.0-alpha.2"))).passed)
    }

    @Test
    fun snapshotsAndMalformedVersionsStop() {
        assertFalse(guard(state(version = "0.1.0-SNAPSHOT", tags = emptyList())).passed)
        assertFalse(guard(state(version = "0.1", tags = emptyList())).passed)
    }

    @Test
    fun theLatestTagIsChosenByVersionOrderAndIgnoresOtherTags() {
        val tags = listOf("v0.1.0-alpha.2", "v0.1.0-alpha.10", "v0.1.0-alpha.9", "release-1", "vnext")
        assertEquals("v0.1.0-alpha.10", latestReleaseTag(tags)?.first)
        assertNull(latestReleaseTag(listOf("vnext")))
    }
}
