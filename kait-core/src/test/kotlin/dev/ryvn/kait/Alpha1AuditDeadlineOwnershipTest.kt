@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class Alpha1AuditDeadlineOwnershipTest {

    @Test
    fun `P2-02 an inner timeout is not reported as the outer deadline`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("x") }
        var failure: Throwable? = null

        agent.runScope {
            failure = runCatching {
                withDeadline(30.seconds) {
                    withTimeout(5.milliseconds) { delay(200.milliseconds) }
                }
            }.exceptionOrNull()
        }

        val thrown = assertNotNull(failure)
        assertFalse(
            thrown is KaitTimeoutException,
            "the 5 ms inner timeout surfaced as the outer deadline's error: ${thrown.message}",
        )
        assertIs<TimeoutCancellationException>(thrown)
    }
}
