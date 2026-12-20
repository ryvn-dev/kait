@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.proofs.koog

import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The declared guarantees are the README table; a change here is a change there. */
class ExecutionGuaranteesTest {
    @Test
    fun theModelPortDeclaresOnlyCancellation() {
        val guarantees = KoogModelPort(ScriptedPromptExecutor(), testModel).guarantees

        assertFalse(guarantees.metered)
        assertFalse(guarantees.admission)
        assertFalse(guarantees.restrictions)
        assertFalse(guarantees.middleware)
        assertFalse(guarantees.deadlineBound)
        assertTrue(guarantees.cancellable)
        assertEquals(ExecutionGuarantees.Unmanaged, guarantees)
    }

    @Test
    fun theToolPortDeclaresAdmissionAndCancellation() {
        val guarantees = koogToolPort(Unit, runId = "run-1") { read(weatherTool()) }.guarantees

        assertFalse(guarantees.metered)
        assertTrue(guarantees.admission)
        assertFalse(guarantees.restrictions)
        assertFalse(guarantees.middleware)
        assertFalse(guarantees.deadlineBound)
        assertTrue(guarantees.cancellable)
    }
}
