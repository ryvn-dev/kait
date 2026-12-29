package dev.ryvn.kait.docs.guide.frameworks;

import dev.ryvn.kait.test.VerifyEffects;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What docs/guide/quarkus-spring-boot.md says of {@link BookingDeskTest} before the repair, and of a wiring that is not right. */
class DeletedBookingTest {
    private final BookingDeskTest test = new BookingDeskTest();

    @Test
    void theDeskThatDeletesTheRowIsFoundAndTheReportReadsAsOnThePage() {
        test.repaired = false;
        assertContains(
            reportOf(test::aGuestWhoCancelsIsToldSoWhereverTheDeskStops),
            "Found: The process stopped right after commit#1 (DELETE FROM bookings). After that \"cancel\" was told \"There is no booking b1.\". Without a stop it is told \"Booking b1 is cancelled.\".",
            String.join(
                "\n",
                "  1. The caller calls \"cancel\".",
                "  2. The database carries out commit#1 (DELETE FROM bookings).",
                "  3. The process stops right after commit#1 [stop-after@commit#1].",
                "  4. A new process starts.",
                "  5. The caller calls \"cancel\" again.",
                "  6. The database carries out commit#2 (DELETE FROM bookings: 0 rows).",
                "  7. \"cancel\" returns \"There is no booking b1.\"."));
    }

    @Test
    void withTheDriverOfTheDatabaseThereIsNothingToStopAt() {
        test.driver = "org.sqlite.JDBC";
        assertContains(reportOf(test::aGuestWhoCancelsIsToldSoWhereverTheDeskStops), "there is nothing to stop at");
    }

    @Test
    void theDeskOfTheOldContextIsNoNewProcess() {
        var first = new BookingDesk[1];
        var report = reportOf(VerifyEffects.of(process -> {
            if (first[0] == null) first[0] = test.start(process);
            else process.kept(test::booked);
            return first[0];
        }).call("cancel", desk -> desk.cancel("b1"))::run);
        assertContains(report, "the service does not start again after a stop");
    }

    private static String reportOf(Runnable search) {
        return assertThrows(AssertionError.class, search::run).getMessage();
    }

    private static void assertContains(String report, String... texts) {
        for (var text : texts) assertTrue(report.contains(text), report);
    }
}
