package dev.ryvn.kait.proofs.langchain4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Java blocks of docs/guide/langchain4j.md are regions of this proof; checkDocSnippets reads Kotlin only. */
class GuidePageTest {
    private static final Pattern BLOCK = Pattern.compile("^```java\\n(.*?)^```$", Pattern.MULTILINE | Pattern.DOTALL);
    private static final Pattern REGION = Pattern.compile("^ *// region \\S+\\n(.*?)^ *// endregion$", Pattern.MULTILINE | Pattern.DOTALL);

    @Test
    void everyJavaBlockIsARegionOfThisProof() throws IOException {
        List<String> regions;
        try (var files = Files.walk(Path.of("src"))) {
            regions = files.filter(file -> file.toString().endsWith(".java")).flatMap(file -> found(REGION, file).stream()).toList();
        }
        var blocks = found(BLOCK, Path.of("../../docs/guide/langchain4j.md"));
        assertEquals(6, blocks.size());
        for (var block : blocks) assertTrue(regions.contains(block), "No region of this proof is:\n" + block);
    }

    private static List<String> found(Pattern pattern, Path file) {
        try {
            return pattern.matcher(Files.readString(file)).results().map(match -> match.group(1).stripTrailing().stripIndent()).toList();
        } catch (IOException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
