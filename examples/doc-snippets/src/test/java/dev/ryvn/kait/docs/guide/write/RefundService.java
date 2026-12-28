package dev.ryvn.kait.docs.guide.write;

import dev.ryvn.kait.ExecutionStore;
import dev.ryvn.kait.WriteOutcome;
import dev.ryvn.kait.core.RecordedWrites;
import java.io.IOException;

/** The payment provider as a Java client has it. */
interface PaymentClient {
    String refund(String order, long cents, String idempotencyKey) throws IOException;

    String find(String idempotencyKey) throws IOException;
}

// region java
class RefundService {
    private final RecordedWrites writes;
    private final PaymentClient payments;

    RefundService(ExecutionStore store, PaymentClient payments) {
        this.writes = new RecordedWrites(store);
        this.payments = payments;
    }

    String refund(String order, long cents) throws InterruptedException {
        WriteOutcome<String> outcome = writes.write(
            "refund-" + order, "refund", cents + " cents",
            key -> payments.refund(order, cents, key), // makes the write
            key -> payments.find(key)); // asks for it later, null when the provider knows none
        if (outcome instanceof WriteOutcome.Done<String> done) return "Refunded, receipt " + done.getValue() + ".";
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }
}
// endregion
