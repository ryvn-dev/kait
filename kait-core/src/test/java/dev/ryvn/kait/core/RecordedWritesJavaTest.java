package dev.ryvn.kait.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.ryvn.kait.KaitConfigurationException;
import dev.ryvn.kait.ToolException;
import dev.ryvn.kait.UnknownWhy;
import dev.ryvn.kait.WriteOutcome;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** A Java caller of {@link RecordedWrites}: no coroutine, no continuation, checked exceptions as Java code has them. */
class RecordedWritesJavaTest {
    /** A payment system as a Java client has it. */
    private static final class Payments {
        final Map<String, String> refunds = new ConcurrentHashMap<>();
        boolean dropsAnswers;

        String refund(String order, String key) throws IOException {
            String earlier = refunds.put(key, "receipt for " + order);
            assertNull(earlier, "refunded two times under " + key);
            if (dropsAnswers) throw new IOException("Connection reset");
            return refunds.get(key);
        }

        String find(String key) {
            return refunds.get(key);
        }
    }

    private final InMemoryExecutionStore store = new InMemoryExecutionStore();
    private final RecordedWrites writes = new RecordedWrites(store);
    private final Payments payments = new Payments();

    /** What an application makes of an outcome. */
    private static String said(WriteOutcome<String> outcome) {
        if (outcome instanceof WriteOutcome.Done<String> done) return done.getValue() + (done.getRepeated() ? " (again)" : "");
        if (outcome instanceof WriteOutcome.NotDone notDone) return notDone.getForTheModel();
        return ((WriteOutcome.Unknown) outcome).getForTheModel();
    }

    @Test
    void aWriteIsMadeAndReadBack() throws Exception {
        for (String expected : List.of("receipt for 42", "receipt for 42 (again)")) {
            assertEquals(expected, said(writes.write("refund-42", "refund", "42", key -> payments.refund("42", key))));
        }
        assertEquals(Map.of("refund-42:refund@1", "receipt for 42"), payments.refunds);
        assertInstanceOf(WriteOutcome.NotDone.class, writes.write("refund-42", "refund", "43", key -> payments.refund("43", key)));
    }

    @Test
    void aCheckedExceptionLeavesTheOutcomeUnknownUntilTheOtherSystemIsAsked() throws Exception {
        payments.dropsAnswers = true;
        var open = assertInstanceOf(
            WriteOutcome.Unknown.class, writes.write("refund-42", "refund", "42", key -> payments.refund("42", key)));
        assertEquals("refund-42:refund@1", open.getKey());
        assertEquals(UnknownWhy.NoCheck.INSTANCE, open.getWhy());
        assertTrue(Duration.between(open.getSince(), Instant.now()).toMinutes() < 5);
        assertTrue(said(open).startsWith("It is not known whether this was done: it may have taken effect. Do not do it again."));

        var broken = assertInstanceOf(
            WriteOutcome.Unknown.class,
            writes.write("refund-42", "refund", "42", key -> payments.refund("42", key), key -> { throw new IOException("Bank down"); }));
        assertEquals("The question to the other system failed: Bank down", assertInstanceOf(UnknownWhy.CheckFailed.class, broken.getWhy()).getMessage());

        assertEquals("receipt for 42 (again)", said(writes.write("refund-42", "refund", "42", key -> payments.refund("42", key), payments::find)));
        assertEquals(1, payments.refunds.size());
    }

    @Test
    void aToolExceptionSaysThatNothingTookEffect() throws Exception {
        var refused = writes.write("refund-42", "refund", "42", key -> { throw new ToolException("refund", "The order is closed.");});
        assertEquals("This was not done: The order is closed.", said(refused));
        assertEquals("receipt for 42", said(writes.write("refund-42", "refund", "42", key -> payments.refund("42", key))));
    }

    @Test
    void aWriteThatTakesTooLongIsInterrupted() throws Exception {
        var interrupted = new AtomicBoolean();
        var open = writes.write("refund-42", "refund", "42", key -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return "never";
        }, payments::find, Duration.ofMillis(200));
        assertEquals(UnknownWhy.NothingFound.INSTANCE, assertInstanceOf(WriteOutcome.Unknown.class, open).getWhy());
        assertTrue(interrupted.get());
    }

    @Test
    void severalStepsRunInOneRun() throws Exception {
        List<String> ran = new ArrayList<>();
        RecordedWrites.Steps<String> order = steps -> {
            String charge = steps.durableStep("charge", 1, "42", () -> { ran.add("charge"); return "charged"; });
            String rate = steps.readStep("rate", 1, "42", () -> { ran.add("rate"); return "3"; });
            String ship = steps.withDeadline(Duration.ofSeconds(30), () -> steps.durableStep("ship", 1, "42", () -> { ran.add("ship"); return "shipped"; }));
            return steps.getRunId() + " " + charge + " " + rate + " " + ship;
        };
        assertEquals("order-42 charged 3 shipped", writes.runScope("order-42", order));
        assertEquals("order-42 charged 3 shipped", writes.runScope("order-42", order, Duration.ofSeconds(30)));
        writes.finishRun("order-42");
        assertEquals(List.of("charge", "rate", "ship"), ran);
    }

    @Test
    void whatTheCodeOfAScopeThrowsIsCaughtByItsClass() throws Exception {
        try {
            writes.runScope("order-42", steps -> {
                throw new IOException("The warehouse is down.");
            });
            throw new AssertionError("no exception came");
        } catch (IOException failure) {
            assertEquals("The warehouse is down.", failure.getMessage());
        }
        String said = writes.runScope("order-42", steps -> {
            try {
                return steps.readStep("rate", 1, "42", () -> { throw new IOException("No rate."); });
            } catch (IOException failure) {
                return failure.getMessage();
            }
        }, Duration.ofSeconds(30));
        assertEquals("No rate.", said);
        String refused = writes.runScope("order-42", steps -> {
            try {
                return steps.durableStep("ship", 1, "42", () -> { throw new ToolException("ship", "The parcel is too heavy."); });
            } catch (ToolException failure) {
                return failure.getMessage();
            }
        });
        assertEquals("KAIT-E104: The parcel is too heavy.", refused);
    }

    @Test
    void aStepKnowsTheStepAroundItAcrossThreads() {
        var refused = assertThrows(KaitConfigurationException.class, () -> writes.runScope("order-42", steps ->
            steps.readStep("reading", 1, "42", () -> steps.durableStep("inner", 1, "42", () -> payments.refund("42", "inner")))));
        assertEquals("KAIT-E146", refused.getCode());
        var write = assertThrows(KaitConfigurationException.class, () -> writes.runScope("order-43", steps ->
            steps.readStep("reading", 1, "42", () -> said(writes.write("refund-42", "refund", "42", key -> payments.refund("42", key))))));
        assertEquals("KAIT-E146", write.getCode());
        assertTrue(payments.refunds.isEmpty());
    }

    @Test
    void manyCallersAtOnceWaitForNoThreadOfEachOther() throws Exception {
        int callers = 200;
        var pool = Executors.newFixedThreadPool(callers);
        try {
            List<Future<String>> answers = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                String order = "order-" + i;
                answers.add(pool.submit(() -> writes.runScope(order, steps ->
                    steps.durableStep("charge", 1, order, () -> { Thread.sleep(50); return order; }), Duration.ofSeconds(60))));
            }
            for (int i = 0; i < callers; i++) assertEquals("order-" + i, answers.get(i).get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anInterruptOfTheCallerEndsTheCall() throws Exception {
        Thread caller = Thread.currentThread();
        assertThrows(InterruptedException.class, () -> writes.write("refund-42", "refund", "42", key -> {
            payments.refund("42", key);
            caller.interrupt();
            Thread.sleep(60_000);
            return "never";
        }));
        assertEquals("receipt for 42 (again)", said(writes.write("refund-42", "refund", "42", key -> payments.refund("42", key), payments::find)));
    }
}
