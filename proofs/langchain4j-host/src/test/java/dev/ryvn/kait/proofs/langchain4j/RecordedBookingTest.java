package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.store.jdbc.JdbcDialect;
import dev.ryvn.kait.store.jdbc.JdbcExecutionStore;
import dev.ryvn.kait.test.VerifyEffects;
import java.nio.file.Path;
import java.util.function.BiFunction;
import javax.sql.DataSource;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import kotlinx.coroutines.Dispatchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The search of {@link BookingDeskTest} for the tools that keep a record. */
class RecordedBookingTest {
    @TempDir
    Path folder;

    @Test
    void aGuestWhoCancelsIsToldSoWhereverTheServiceStops() {
        search(RecordedBookingTools::new).run();
    }

    @Test
    void aRecordInACommitOfItsOwnLeavesTheOutcomeUnknown() {
        var report = assertThrows(AssertionError.class, search(SeparatelyRecordedBookingTools::new)::run).getMessage();
        assertTrue(report.contains("Broken rule: A stop changes nothing that a caller is told."), report);
        assertTrue(report.contains("It is not known whether this was done"), report);
    }

    private VerifyEffects<BookingDesk> search(BiFunction<DataSource, JdbcExecutionStore, Object> tools) {
        return VerifyEffects.of(process -> {
                DataSource database = process.stopping(process.kept(() -> BookingDeskTest.newDatabase(folder)));
                // region store
                var store = new JdbcExecutionStore(database, JdbcDialect.Sqlite, "kait_", process.getClock(), Dispatchers.getIO());
                BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, (scope, next) -> store.createSchema(next));
                // endregion
                return BookingDesk.open(new ScriptedModel(), tools.apply(database, store));
            })
            .call("cancel", desk -> desk.chat("Please cancel my booking b1."));
    }
}
