@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.OperationEvent
import dev.ryvn.kait.core.OperationEvent.AnsweredWithoutHandler
import dev.ryvn.kait.core.OperationEvent.ApprovalDenied
import dev.ryvn.kait.core.OperationEvent.ApprovalEdited
import dev.ryvn.kait.core.OperationEvent.ApprovalExpired
import dev.ryvn.kait.core.OperationEvent.ApprovalGranted
import dev.ryvn.kait.core.OperationEvent.ApprovalNeeded
import dev.ryvn.kait.core.OperationEvent.EndedCancelled
import dev.ryvn.kait.core.OperationEvent.EndedCompleted
import dev.ryvn.kait.core.OperationEvent.EndedFailed
import dev.ryvn.kait.core.OperationEvent.EndedRejected
import dev.ryvn.kait.core.OperationEvent.EndedUnknown
import dev.ryvn.kait.core.OperationEvent.GateAllowed
import dev.ryvn.kait.core.OperationEvent.GateDenied
import dev.ryvn.kait.core.OperationEvent.HandlerCalled
import dev.ryvn.kait.core.OperationEvent.Refused
import dev.ryvn.kait.core.OperationEvent.ReplayedCompleted
import dev.ryvn.kait.core.OperationEvent.ReplayedFailed
import dev.ryvn.kait.core.OperationEvent.ReplayedRejected
import dev.ryvn.kait.core.OperationState
import dev.ryvn.kait.core.ToolOperation
import dev.ryvn.kait.core.endedWith
import dev.ryvn.kait.core.operationStateDiagram
import dev.ryvn.kait.core.operationTransitions
import dev.ryvn.kait.core.outcomeOf
import dev.ryvn.kait.core.thrownEvent
import dev.ryvn.kait.core.transition
import kotlinx.coroutines.CancellationException
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToolOperationTransitionTest {
    private class Walk(val name: String, val events: List<OperationEvent>, val ends: OperationState, val reports: ToolCallOutcome?)

    private fun walk(name: String, vararg events: OperationEvent, ends: OperationState, reports: ToolCallOutcome?) =
        Walk(name, events.toList(), ends, reports)

    private val walks = listOf(
        walk("a read that runs", GateAllowed, HandlerCalled, EndedCompleted, ends = OperationState.Confirmed, reports = ToolCallOutcome.Completed),
        walk("arguments that are not JSON", Refused, ends = OperationState.Denied, reports = ToolCallOutcome.Rejected),
        walk("a denied allow check", GateDenied, ends = OperationState.Denied, reports = ToolCallOutcome.Rejected),
        walk("a read cancelled while its allow check waits", EndedCancelled, ends = OperationState.Cancelled, reports = ToolCallOutcome.Cancelled),
        walk("an error thrown by a restriction", EndedFailed, ends = OperationState.Failed, reports = ToolCallOutcome.Failed),
        walk("a write cancelled while its allow check waits", EndedUnknown, ends = OperationState.Unknown, reports = ToolCallOutcome.Unknown),
        walk(
            "an approved call that runs", ApprovalNeeded, ApprovalGranted, HandlerCalled, EndedCompleted,
            ends = OperationState.Confirmed, reports = ToolCallOutcome.Completed,
        ),
        walk(
            "an approved call whose arguments a person changed", ApprovalNeeded, ApprovalEdited, HandlerCalled, EndedCompleted,
            ends = OperationState.Confirmed, reports = ToolCallOutcome.Completed,
        ),
        walk("an approver's denial", ApprovalNeeded, ApprovalDenied, ends = OperationState.Rejected, reports = ToolCallOutcome.Rejected),
        walk("an expired approval", ApprovalNeeded, ApprovalExpired, ends = OperationState.Expired, reports = ToolCallOutcome.Rejected),
        walk("a recorded result", ApprovalNeeded, ReplayedCompleted, ends = OperationState.Confirmed, reports = ToolCallOutcome.Completed),
        walk("a recorded failure", ApprovalNeeded, ReplayedFailed, ends = OperationState.Failed, reports = ToolCallOutcome.Failed),
        walk("a recorded denial", ApprovalNeeded, ReplayedRejected, ends = OperationState.Rejected, reports = ToolCallOutcome.Rejected),
        walk(
            "a read cancelled while its approval is read", ApprovalNeeded, EndedCancelled,
            ends = OperationState.Cancelled, reports = ToolCallOutcome.Cancelled,
        ),
        walk("a failed approval store write", ApprovalNeeded, EndedFailed, ends = OperationState.Failed, reports = ToolCallOutcome.Failed),
        walk(
            "a write cancelled while its approval is read", ApprovalNeeded, EndedUnknown,
            ends = OperationState.Unknown, reports = ToolCallOutcome.Unknown,
        ),
        walk("a middleware answer", GateAllowed, AnsweredWithoutHandler, ends = OperationState.Substituted, reports = null),
        walk(
            "a middleware answer to a call whose child agent an earlier process started", GateAllowed, HandlerCalled, AnsweredWithoutHandler,
            ends = OperationState.Substituted, reports = null,
        ),
        walk(
            "an answer to a call that waits for a person", ApprovalNeeded, AnsweredWithoutHandler,
            ends = OperationState.Substituted, reports = null,
        ),
        walk(
            "an approval that expired before the handler", ApprovalNeeded, ApprovalGranted, ApprovalExpired,
            ends = OperationState.Expired, reports = ToolCallOutcome.Rejected,
        ),
        walk("a call limit before the handler", GateAllowed, EndedRejected, ends = OperationState.Denied, reports = ToolCallOutcome.Rejected),
        walk("a read cancelled before the handler", GateAllowed, EndedCancelled, ends = OperationState.Cancelled, reports = ToolCallOutcome.Cancelled),
        walk("a write refused with KAIT-E218", GateAllowed, EndedFailed, ends = OperationState.Failed, reports = ToolCallOutcome.Failed),
        walk("a write cancelled before the handler", GateAllowed, EndedUnknown, ends = OperationState.Unknown, reports = ToolCallOutcome.Unknown),
        walk("a failing handler", GateAllowed, HandlerCalled, EndedFailed, ends = OperationState.Failed, reports = ToolCallOutcome.Failed),
        walk("a write that may have landed", GateAllowed, HandlerCalled, EndedUnknown, ends = OperationState.Unknown, reports = ToolCallOutcome.Unknown),
        walk("a read cancelled while it runs", GateAllowed, HandlerCalled, EndedCancelled, ends = OperationState.Cancelled, reports = ToolCallOutcome.Cancelled),
        walk("a handler that denies", GateAllowed, HandlerCalled, EndedRejected, ends = OperationState.Denied, reports = ToolCallOutcome.Rejected),
    )

    @Test
    fun `every walk ends where it should and reports its stable outcome`() {
        for (walk in walks) {
            val end = walk.events.fold(OperationState.Proposed, ::transition)
            assertEquals(walk.ends, end, walk.name)
            assertTrue(end.terminal, "${walk.name} ends in $end, which is not terminal")
            assertEquals(walk.reports, outcomeOf(end), walk.name)
        }
    }

    @Test
    fun `the walks take every declared transition`() {
        val taken = walks.flatMap { walk ->
            walk.events.runningFold(OperationState.Proposed, ::transition).zip(walk.events)
        }.toSet()
        val declared = operationTransitions.map { it.from to it.event }
        assertEquals(declared.size, declared.toSet().size, "the table declares a move twice")
        val untaken = declared.filter { it !in taken }
        assertTrue(untaken.isEmpty(), "no walk takes ${untaken.joinToString()}")
    }

    @Test
    fun `every move the table does not declare is rejected`() {
        val declared = operationTransitions.associateBy { it.from to it.event }
        for (state in OperationState.entries) {
            for (event in OperationEvent.entries) {
                val move = declared[state to event]
                if (move != null) {
                    assertFalse(state.terminal, "terminal $state has a move on $event")
                    assertEquals(move.to, transition(state, event))
                } else {
                    assertFailsWith<IllegalStateException>("$state on $event") { transition(state, event) }
                }
            }
        }
    }

    @Test
    fun `an outcome a call ends with is the outcome it reports`() {
        for (outcome in ToolCallOutcome.entries) {
            assertEquals(outcome, outcomeOf(transition(OperationState.Executing, endedWith(outcome))))
        }
        val expired = ExecutionConflictException("run-1", ExecutionConflictReason.ApprovalExpired)
        assertEquals(ApprovalExpired, thrownEvent(OperationState.AwaitingApproval, expired, ToolCallOutcome.Failed))
        assertEquals(ApprovalExpired, thrownEvent(OperationState.Authorized, expired, ToolCallOutcome.Failed))
        assertEquals(EndedUnknown, thrownEvent(OperationState.Authorized, CancellationException("stop"), ToolCallOutcome.Unknown))
    }

    @Test
    fun `the handler starts once and only from Authorized`() {
        val operation = ToolOperation()
        assertFalse(operation.startHandler())
        operation.on(GateAllowed)
        assertTrue(operation.startHandler())
        assertFalse(operation.startHandler())
        assertEquals(OperationState.Executing, operation.state)
        assertEquals(OperationState.Confirmed, operation.settle(ToolCallOutcome.Completed))

        val answered = ToolOperation()
        answered.on(GateAllowed)
        assertEquals(OperationState.Substituted, answered.settle(ToolCallOutcome.Failed))
    }

    @Test
    fun `the checked in state diagram is the table's`() {
        val doc = listOf(File("../docs/tool-operation-states.md"), File("docs/tool-operation-states.md")).first { it.isFile }
        val text = doc.readText()
        val diagram = text.substringAfter("```mermaid\n", "").substringBefore("```")
        assertEquals(
            operationStateDiagram(), diagram,
            "docs/tool-operation-states.md is stale: replace its mermaid block with\n${operationStateDiagram()}",
        )
    }
}
