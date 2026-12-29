package dev.ryvn.kait.test.desk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ryvn.kait.test.HostProcess;
import dev.ryvn.kait.test.VerifyEffects;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** What a report asks a test in Java to add is Java. */
class VerifyEffectsJavaTest {
    private static DataSource database(HostProcess process) {
        return process.stopping(process.kept(() -> DatabasesKt.newDatabase()));
    }

    private static String found(VerifyEffects<?> search) {
        var report = assertThrows(AssertionError.class, search::run).getMessage();
        assertNoKotlin(report);
        return report;
    }

    private static String passed(VerifyEffects<?> search) {
        var before = System.out;
        var printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true, StandardCharsets.UTF_8));
        try {
            search.run();
        } finally {
            System.setOut(before);
        }
        var report = printed.toString(StandardCharsets.UTF_8);
        assertNoKotlin(report);
        return report;
    }

    private static void assertNoKotlin(String report) {
        for (var kotlin : new String[] {"listOf(", "app =", "{ }", "24.hours", "the app block", "{ ... }"}) assertFalse(report.contains(kotlin), report);
    }

    private static void assertContains(String report, String part) {
        assertTrue(report.contains(part), report);
    }

    @Test
    void theReplayOfAFindingIsAMethodOfTheSearch() {
        var report = found(VerifyEffects.of(process -> new DeletingDesk(database(process))).call("cancel", desk -> desk.cancel("b1")));
        assertEquals(
            "verifyEffects found a counterexample. Broken rule: A stop changes nothing that a caller is told. This is a rule of Kait. " +
                "Replay it with .replay(\"stop-after@commit#1\")",
            report.lines().findFirst().orElseThrow());
        assertContains(report, "\nAdd  .replay(\"stop-after@commit#1\")  before .run() and leave it there: it runs first, and the search goes on after it.\n");

        var pass = passed(VerifyEffects.of(process -> new BookingDesk(database(process)))
            .call("cancel", desk -> desk.cancel("b1"))
            .replay("stop-after@commit#1"));
        assertContains(pass, "1 without a fault, 1 replayed\n");
        assertContains(pass.lines().findFirst().orElseThrow(), " Not rebuilt by VerifyEffects.of(...): static fields, files, threads and other systems.");
    }

    @Test
    void theOtherRulesThatBrokeNameTheirReplayInJavaToo() {
        var report = found(VerifyEffects.of(process -> new RememberingDesk(database(process)))
            .call("cancel", desk -> desk.cancel("b1"))
            .invariant("nothing is noted twice", (process, desk) -> {
                if (DatabasesKt.requests(database(process)).size() > 1) throw new AssertionError("noted twice");
            }));
        assertContains(report, "This is your rule. Replay it with .replay(\"stop-after@commit#1\")");
    }

    @Test
    void anotherAnswerThatIsAsTrueIsAcceptedAsTheReportSays() {
        var search = VerifyEffects.of(process -> new FrankDesk(database(process))).call("cancel", desk -> desk.cancel("b1"));
        assertContains(
            found(search),
            "\nOnly if both answers are true, say so in the scenario, and the search takes them for the same: " +
                ".sameAnswer(\"cancel\", (first, repeat) -> repeat.equals(\"Booking b1 was already cancelled.\"))\n");
        var pass = passed(VerifyEffects.of(process -> new FrankDesk(database(process)))
            .call("cancel", desk -> desk.cancel("b1"))
            .sameAnswer("cancel", (first, repeat) -> repeat.equals("Booking b1 was already cancelled.")));
        assertContains(pass, "which sameAnswer of the scenario accepts: \"cancel\".");
    }

    @Test
    void aCommitWhoseAnswerIsLostIsFoundInADeskThatBlamesItAndNotInOneThatLooksAgain() {
        var report = found(VerifyEffects.of(process -> new BlamingDesk(database(process))).call("cancel", desk -> desk.cancel("b1")));
        assertEquals(
            "verifyEffects found a counterexample. Broken rule: A commit that reports a failure misleads no caller. This is a rule of Kait. " +
                "Replay it with .replay(\"lost@commit#1\")",
            report.lines().findFirst().orElseThrow());
        assertContains(report, "say so in the scenario: .sameAnswer(\"cancel\", (first, repeat) -> repeat.equals(\"That did not work. b1 is not cancelled.\"))\n");
        var pass = passed(VerifyEffects.of(process -> new LookingDesk(database(process))).call("cancel", desk -> desk.cancel("b1")));
        assertContains(pass, " x unsent: a commit fails and never arrives\n");
    }

    @Test
    void theLifetimeOfAKeyIsADurationOfJava() {
        VerifyEffects.App<RefundDesk> app = process -> new RefundDesk(
            database(process), (order, cents, key) -> process.getSystem().actBlocking(key, () -> "receipt for " + order));
        assertContains(found(VerifyEffects.of(app).call("refund", desk -> desk.refund("o1", 50))), "say for how long: .keyLifetime(Duration.ofHours(24)).");
        passed(VerifyEffects.of(app).call("refund", desk -> desk.refund("o1", 50)).keyLifetime(Duration.ofHours(24)));
        var zero = assertThrows(IllegalArgumentException.class, VerifyEffects.of(app).call("refund", desk -> desk.refund("o1", 50)).keyLifetime(Duration.ZERO)::run);
        assertContains(zero.getMessage(), "such as Duration.ofHours(24), or leave it out.");
    }

    @Test
    void aSearchThatCannotBeginSaysInJavaWhatToPass() {
        var nowhere = found(VerifyEffects.of(process -> new BookingDesk(DatabasesKt.newDatabase())).call("cancel", desk -> desk.cancel("b1")));
        assertContains(nowhere, "through stopping: VerifyEffects.of(process -> new BookingDesk(process.stopping(process.kept(() -> newDatabase())))). If its write");
        assertContains(nowhere, "wrap that one call: process.getSystem().actBlocking(\"refund o1 50\", () -> payments.refund(\"o1\", 50)).");

        var opened = new BookingDesk[1];
        var once = found(VerifyEffects.of(process -> {
            var database = database(process);
            if (opened[0] == null) opened[0] = new BookingDesk(database);
            return opened[0];
        }).call("cancel", desk -> desk.cancel("b1")));
        assertContains(once, "after a stop: the lambda of VerifyEffects.of gives back the same object each time, ");
        assertContains(once, "say how in the scenario: .restart(process -> ...), which returns the service.");

        var noCall = assertThrows(IllegalArgumentException.class, VerifyEffects.of(process -> new BookingDesk(database(process)))::run);
        assertEquals("verifyEffects got no call. Say what a caller does: .call(\"request\", service -> service.request(\"p1\")).", noCall.getMessage());
    }
}
