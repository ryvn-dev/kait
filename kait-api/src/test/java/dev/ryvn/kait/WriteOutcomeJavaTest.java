package dev.ryvn.kait;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.StringWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How Java reads a {@link WriteOutcome}: with {@code fold} on every JDK, and with a {@code switch} that needs no default from 21. */
class WriteOutcomeJavaTest {
    private static final List<WriteOutcome<String>> OUTCOMES = List.of(
        new WriteOutcome.Done<>("R-7", false),
        new WriteOutcome.NotDone("closed", "This was not done."),
        new WriteOutcome.Unknown("refund-42", UnknownWhy.NoCheck.INSTANCE, null, null, "Not known yet."));

    @Test
    void foldReadsEachCaseInOneStatement() {
        var said = OUTCOMES.stream()
            .map(outcome -> outcome.fold(done -> "Receipt " + done.getValue(), notDone -> notDone.getForTheModel(), unknown -> unknown.getForTheModel()))
            .collect(Collectors.toList());
        assertEquals(List.of("Receipt R-7", "This was not done.", "Not known yet."), said);
        var statuses = OUTCOMES.stream().map(outcome -> outcome.<Integer>fold(done -> 200, notDone -> 409, unknown -> 202)).collect(Collectors.toList());
        assertEquals(List.of(200, 409, 202), statuses);
    }

    @Test
    void theClassFileNamesTheThreeCases() {
        assertTrue(WriteOutcome.class.isSealed());
        assertEquals(
            Set.of(WriteOutcome.Done.class, WriteOutcome.NotDone.class, WriteOutcome.Unknown.class), Set.of(WriteOutcome.class.getPermittedSubclasses()));
        assertTrue(UnknownWhy.class.isSealed());
    }

    @Test
    void aSwitchOfJava21IsCompleteWithoutADefault(@TempDir Path dir) throws Exception {
        assumeTrue(Runtime.version().feature() >= 21, "a switch over patterns needs JDK 21");
        var source = Files.writeString(dir.resolve("Reader.java"), """
            import dev.ryvn.kait.UnknownWhy;
            import dev.ryvn.kait.WriteOutcome;

            public class Reader {
                public static String read(WriteOutcome<String> outcome) {
                    return switch (outcome) {
                        case WriteOutcome.Done<String> done -> done.getValue();
                        case WriteOutcome.NotDone notDone -> notDone.getForTheModel();
                        case WriteOutcome.Unknown unknown -> unknown.getForTheModel() + why(unknown.getWhy());
                    };
                }

                private static String why(UnknownWhy why) {
                    return switch (why) {
                        case UnknownWhy.NoCheck none -> " (nobody asked)";
                        case UnknownWhy.NothingFound nothing -> " (nothing found)";
                        case UnknownWhy.CheckFailed failed -> " (" + failed.getMessage() + ")";
                        case UnknownWhy.StillRunning running -> " (still running)";
                    };
                }
            }
            """);
        var said = new StringWriter();
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            var options = List.of("--release", "21", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", dir.toString());
            assertTrue(compiler.getTask(said, files, null, options, null, files.getJavaFileObjects(source)).call(), said.toString());
        }
        try (var loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, getClass().getClassLoader())) {
            var read = loader.loadClass("Reader").getMethod("read", WriteOutcome.class);
            assertEquals("R-7", read.invoke(null, OUTCOMES.get(0)));
            assertEquals("This was not done.", read.invoke(null, OUTCOMES.get(1)));
            assertEquals("Not known yet. (nobody asked)", read.invoke(null, OUTCOMES.get(2)));
        }
    }
}
