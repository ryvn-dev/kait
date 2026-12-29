package dev.ryvn.kait.proofs.langchain4j;

import dev.ryvn.kait.test.VerifyEffects;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * LangChain4j makes a tool result for the model of what a tool throws, and so of the search's own stop. The desk of the stopped
 * process then answers as if nothing had stopped, and the search has to know better.
 */
class StopInAToolTest {
    @TempDir
    Path folder;

    @Test
    void whatAStoppedDeskSaysIsNoAnswer() {
        Set<String> returned = new HashSet<>();
        VerifyEffects.of(process -> BookingDesk.open(
                new ScriptedModel(), new BookingTools(process.stopping(process.kept(() -> BookingDeskTest.newDatabase(folder))))))
            .call("cancel", desk -> {
                var answer = desk.chat("Please cancel my booking b1.");
                returned.add(answer.replaceFirst(" a commit in .*", ""));
                return answer;
            })
            .run(); // passes: nobody was told what the stopped desk said
        var notCancelled = "The connection to the database broke during the commit."; // true: that commit never arrived
        assertEquals(Set.of("Booking b1 is cancelled.", "The process stopped before", "The process stopped after", notCancelled), returned);
    }
}
