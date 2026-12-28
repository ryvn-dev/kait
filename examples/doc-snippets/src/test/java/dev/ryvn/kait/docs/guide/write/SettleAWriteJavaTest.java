package dev.ryvn.kait.docs.guide.write;

import dev.ryvn.kait.ExecutionConflictException;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.core.OpenWrite;
import dev.ryvn.kait.core.RecordedWrites;
import dev.ryvn.kait.core.StoredRuns;
import dev.ryvn.kait.store.jdbc.JdbcDialect;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SettleAWriteJavaTest {
    @TempDir
    Path folder;

    private JdbcExecutionStore store;

    @BeforeEach
    void open() throws Exception {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + folder.resolve("app.db"));
        store = new JdbcExecutionStore(dataSource, JdbcDialect.Sqlite);
        store.createSchemaBlocking();
    }

    // region settle
    @Test
    void annSettlesARefundWhoseAnswerWasLost() throws Exception {
        var writes = new RecordedWrites(store);
        var runs = new StoredRuns(store);
        writes.write("refund-42", "refund", "1900 cents", key -> { throw new IOException("Connection reset"); });

        OpenWrite open = runs.openWrites().get(0); // the oldest; its key is what to ask the bank by
        assertEquals("refund-42:refund@1", open.getUnknown().getKey());
        runs.reconcileCompleted(open.getRunId(), open.getStep(), "receipt 7", "ann", "On the bank's list of today.");

        var again = writes.write("refund-42", "refund", "1900 cents", key -> "a second refund"); // does not run
        assertEquals(new WriteOutcome.Done<>("receipt 7", true), again);
        assertEquals("ann", runs.settledBy("refund-42", open.getStep()).getBy());
    }
    // endregion

    @Test
    void anotherAnswerIsRefused() throws Exception {
        annSettlesARefundWhoseAnswerWasLost();
        var runs = new StoredRuns(store);
        var step = runs.loadRun("refund-42").getSteps().get(0).getStep();
        String said = "";
        // region refused
        try {
            runs.reconcileFailed("refund-42", step, "The bank has no such refund.", "bob", null);
        } catch (ExecutionConflictException refused) {
            said = refused.getReason() + ", settled by " + runs.settledBy("refund-42", step).getBy();
        }
        // endregion
        assertEquals("StepCompleted, settled by ann", said);
    }
}
