package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.test.VerifyEffects;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@link BookingDeskTest} reports for the tools as they were first written. */
class DeletedBookingTest {
    @TempDir
    Path folder;

    @Test
    void aGuestWhoAsksAgainAfterAStopIsToldThatThereIsNoBooking() {
        var search = VerifyEffects.of(process -> BookingDesk.open(
                new ScriptedModel(), new DeletingBookingTools(process.stopping(process.kept(() -> BookingDeskTest.newDatabase(folder))))))
            .call("cancel", desk -> desk.chat("Please cancel my booking b1."));
        var report = assertThrows(AssertionError.class, search::run).getMessage();
        assertTrue(report.contains("Broken rule: A stop changes nothing that a caller is told."), report);
        assertTrue(report.contains("Told at last: \"cancel\" was told \"There is no booking b1.\"."), report);
        assertTrue(report.contains("The history, stop-after@commit#1:"), report);
    }
}
