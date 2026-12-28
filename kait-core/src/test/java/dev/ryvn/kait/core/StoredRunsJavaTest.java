package dev.ryvn.kait.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ryvn.kait.ExecutionConflictException;
import dev.ryvn.kait.ExecutionConflictReason;
import dev.ryvn.kait.RunSnapshot;
import dev.ryvn.kait.RunStatus;
import dev.ryvn.kait.StepKey;
import dev.ryvn.kait.UnknownWhy;
import dev.ryvn.kait.WriteOutcome;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What an operator does from Java with {@link StoredRuns}: no coroutine, no serializer, no static of a Kotlin file. */
class StoredRunsJavaTest {
    private static final StepKey REFUND = new StepKey("refund", 1);

    private final InMemoryExecutionStore store = new InMemoryExecutionStore();
    private final RecordedWrites writes = new RecordedWrites(store);
    private final StoredRuns runs = new StoredRuns(store);

    /** A refund whose answer is lost on the way. */
    private void loseTheAnswerOf(String runId) throws InterruptedException {
        var lost = writes.write(runId, "refund", "1900 cents", key -> { throw new IOException("Connection reset"); });
        assertInstanceOf(WriteOutcome.Unknown.class, lost);
    }

    private String again(String runId) throws InterruptedException {
        return writes.write(runId, "refund", "1900 cents", key -> "made under " + key)
            .fold(done -> done.getValue(), notDone -> notDone.getReason(), unknown -> "unknown");
    }

    @Test
    void aWriteIsListedSettledAsDoneAndReadBack() throws Exception {
        loseTheAnswerOf("refund-42");
        OpenWrite open = runs.openWrites().get(0);
        assertEquals("refund-42", open.getRunId());
        assertEquals(REFUND, open.getStep());
        assertNull(open.getToolName());
        assertEquals("refund-42:refund@1", open.getUnknown().getKey());
        assertEquals(UnknownWhy.NoCheck.INSTANCE, open.getUnknown().getWhy());
        assertNull(runs.settledBy("refund-42", REFUND));

        runs.reconcileCompleted(open.getRunId(), open.getStep(), "receipt 7", "ann", "On the bank's list of today.");

        assertEquals(List.of(), runs.openWrites());
        assertEquals("receipt 7", again("refund-42"));
        SettledBy settled = runs.settledBy("refund-42", REFUND);
        assertEquals("ann", settled.getBy());
        assertEquals("On the bank's list of today.", settled.getNote());
        assertTrue(!settled.getAt().isBefore(open.getUnknown().getSince()));
    }

    @Test
    void aWriteSettledAsNotDoneIsMadeAgainUnderANewKey() throws Exception {
        loseTheAnswerOf("refund-42");
        runs.reconcileFailed("refund-42", REFUND, "The bank has no such refund.", "ann", null);
        assertEquals("ann", runs.settledBy("refund-42", REFUND).getBy());
        assertNull(runs.settledBy("refund-42", REFUND).getNote());
        assertEquals("made under refund-42:refund@2", again("refund-42"));
    }

    @Test
    void aSecondOtherAnswerIsRefusedAndTheFirstStays() throws Exception {
        loseTheAnswerOf("refund-42");
        runs.reconcileCompleted("refund-42", REFUND, "receipt 7", "ann", null);
        try {
            runs.reconcileFailed("refund-42", REFUND, "The bank has no such refund.", "bob", null);
            throw new AssertionError("no exception came");
        } catch (ExecutionConflictException refused) {
            assertEquals("KAIT-E126", refused.getCode());
            assertEquals(ExecutionConflictReason.StepCompleted, refused.getReason());
            assertEquals(REFUND, refused.getStep());
        }
        assertThrows(ExecutionConflictException.class, () -> runs.reconcileCompleted("refund-42", REFUND, "receipt 8", "bob", null));
        assertEquals("ann", runs.settledBy("refund-42", REFUND).getBy());
        assertEquals("receipt 7", again("refund-42"));
    }

    @Test
    void openWritesComeTheOldestFirstInPages() throws Exception {
        for (String runId : List.of("refund-3", "refund-1", "refund-2")) {
            loseTheAnswerOf(runId);
            Thread.sleep(5);
        }
        var first = runs.openWrites(2, null);
        assertEquals(List.of("refund-3", "refund-1"), first.stream().map(OpenWrite::getRunId).toList());
        assertEquals(List.of("refund-2"), runs.openWrites(2, first.get(1)).stream().map(OpenWrite::getRunId).toList());
    }

    @Test
    void theRunsOfAnOperatorsPageAreRead() throws Exception {
        again("refund-1");
        loseTheAnswerOf("refund-2");
        assertEquals(List.of("refund-1", "refund-2"), runs.listRuns(10).stream().map(RunSnapshot::getRunId).toList());
        assertEquals(List.of("refund-1"), runs.listRuns(10, null, RunStatus.Finished, null).stream().map(RunSnapshot::getRunId).toList());
        assertEquals(List.of("refund-2"), runs.listRuns(10, "refund-1", null, null).stream().map(RunSnapshot::getRunId).toList());

        assertEquals(REFUND, runs.loadRun("refund-2").getOutcomeUnknown().get(0).getStep());
        assertNull(runs.loadRun("refund-9"));
        assertNull(runs.settledBy("refund-9", REFUND));

        String record = runs.runRecord("refund-2");
        assertTrue(record.startsWith("{\"summary\":{") && record.contains("\"next\":\"reconcile\""), record);
        try {
            runs.runRecord("refund-9");
            throw new AssertionError("no exception came");
        } catch (ExecutionConflictException refused) {
            assertEquals(ExecutionConflictReason.RunNotFound, refused.getReason());
        }
    }
}
