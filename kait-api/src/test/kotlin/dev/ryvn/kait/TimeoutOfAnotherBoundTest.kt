@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class TimeoutOfAnotherBoundTest {
    @Test
    fun `a timeout of a bound that is not the agent's names that bound and where to raise it, never createAgent`() {
        val timeout = KaitTimeoutException(30.seconds).withBound("readChildren 'ask'", "Branch 'b' was still running. Raise the timeout argument of readChildren.")

        assertEquals("KAIT-E103: readChildren 'ask' timed out after 30s. Branch 'b' was still running. Raise the timeout argument of readChildren.", timeout.message)
        assertEquals(30.seconds, timeout.timeout)
        assertFalse(timeout.perModelCall)
        assertEquals("KAIT-E103", timeout.code)
        assertEquals(RunOutcome.BudgetExceeded, timeout.outcome)
    }

    @Test
    fun `the agent's own timeout still says where the agent's timeout is set`() {
        assertEquals(
            "KAIT-E103: Agent run timed out after 1s. Raise timeout in createAgent { timeout = ... }, set timeout = null to disable it, or shorten the task.",
            KaitTimeoutException(1.seconds).message,
        )
    }
}
