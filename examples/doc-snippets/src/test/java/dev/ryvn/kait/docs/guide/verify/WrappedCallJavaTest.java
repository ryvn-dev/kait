package dev.ryvn.kait.docs.guide.verify;

import dev.ryvn.kait.test.HostProcess;
import dev.ryvn.kait.test.VerifyEffects;
import java.io.IOException;
import java.time.Duration;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A service in Java whose client throws checked exceptions, with its one call wrapped. */
class WrappedCallJavaTest {
    private static class Refunds {
        private final HostProcess process;

        Refunds(HostProcess process) {
            this.process = process;
        }

        String refund(String order) {
            return process.getSystem().actBlocking("refund " + order, () -> refundAtTheBank(order));
        }

        private static String refundAtTheBank(String order) throws IOException {
            if (order.isEmpty()) throw new IOException("no order");
            return "receipt for " + order;
        }
    }

    @Test
    void aRefundIsPaidTwiceAfterAStop() {
        var search = VerifyEffects.of(Refunds::new).call("refund", desk -> desk.refund("o1"));
        AssertionError found = assertThrows(AssertionError.class, search::run);
        assertTrue(found.getMessage().contains("Replay it with replay = listOf(\"stop-after@act#1\")"), found.getMessage());
    }

    @Test
    void aRefundUnderAKeyThatTheBankKeepsIsPaidOnce() {
        VerifyEffects.of(Refunds::new)
            .call("refund", desk -> desk.refund("o1"))
            .invariant("one refund is made", (process, desk) -> assertEquals(1, process.getSystem().getEffects().size()))
            .keyLifetime(Duration.ofHours(24))
            .replay("stop-after@act#1")
            .budget(50)
            .run();
    }
}
