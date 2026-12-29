package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.test.VerifyEffects;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link BookingDeskTest} reports for the tools as they were first written. */
class DeletedBookingTest {
    @TempDir
    Path folder;

    @Test
    void aGuestWhoAsksAgainAfterAStopIsToldThatThereIsNoBooking() {
        var report = reportOf(search());
        assertTrue(report.contains("Broken rule: A stop changes nothing that a caller is told."), report);
        assertTrue(report.contains("Told at last: \"cancel\" was told \"There is no booking b1.\"."), report);
        assertTrue(report.contains("The history, stop-after@commit#1:"), report);
        assertTrue(report.contains("The database carries out commit#1 (DELETE FROM bookings)."), report);
        assertFalse(report.contains("both answers are true"), report);
    }

    @Test
    void theKeptHistoryFailsWhenTheFaultComesBack() throws IOException {
        var kept = Path.of("src/test/resources/kait/cancel-booking");
        var copy = Files.createDirectories(folder.resolve("cancel-booking/histories")).getParent(); // a folder belongs to one test
        for (var file : List.of("promises.txt", "histories/43e76b14.txt")) Files.copy(kept.resolve(file), copy.resolve(file));
        var report = reportOf(search().keep(copy));
        assertTrue(report.contains("It was played first, as every kept history is"), report);
    }

    private VerifyEffects<BookingDesk> search() {
        return VerifyEffects.of(process -> BookingDesk.open(
                new ScriptedModel(), new DeletingBookingTools(process.stopping(process.kept(() -> BookingDeskTest.newDatabase(folder))))))
            .call("cancel", desk -> desk.chat("Please cancel my booking b1."));
    }

    private static String reportOf(VerifyEffects<BookingDesk> search) {
        return assertThrows(AssertionError.class, search::run).getMessage();
    }
}
