package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals

class PendingApprovalResumeTest {

    @Test
    @Ignore("No durable run, persisted pending approval or resume exists yet.")
    fun `a run restarted while waiting for approval resumes from the same snapshot`() = runTest {
        // Given a durable booking run that searched hotels (a completed step) and then suspended
        //   on a pending approval bound to create_booking(hotel-1, 240 USD) for principal alice,
        //   with the run snapshot and the pending action persisted in an execution store.
        // When the process restarts, a new runtime loads the store, and alice approves the pending action.
        // Then the run resumes from the persisted snapshot: the search step is reused, not re-run,
        //   the model is not asked again for the steps before the approval,
        //   and create_booking executes once with exactly the approved arguments.
        val searches = AtomicInteger()
        val bookings = AtomicInteger()
        missingRuntime("a durable run with a persisted pending approval and resume after restart")
        assertEquals(1, searches.get())
        assertEquals(1, bookings.get())
    }

    @Test
    @Ignore("No approval bound to a tool-call snapshot with an expiry exists yet.")
    fun `an approval for an expired quote is not reused on resume`() = runTest {
        // Given a pending approval for create_booking(hotel-1, 240 USD) whose quote expires at 12:00,
        //   persisted while the run waits.
        // When the run resumes after 12:00 with that approval, or with arguments that differ from the approved snapshot.
        // Then create_booking does not execute, the old approval is not reused,
        //   and the run asks for a new approval on the refreshed quote.
        val bookings = AtomicInteger()
        missingRuntime("approval bound to tool identity, canonical arguments, principal and expiry")
        assertEquals(0, bookings.get())
    }
}
