package dev.ryvn.kait;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How Java makes a message with files: static factories, optional arguments left out, and a lambda that may throw IOException. */
class UserInputJavaTest {
    private static byte[] read(InputFile file) throws IOException {
        try (InputStream open = file.open()) {
            return open.readAllBytes();
        }
    }

    @Test
    void aFileComesFromAPathFromBytesOrFromAFunction(@TempDir Path folder) throws Exception {
        byte[] bytes = "scan".getBytes();
        Path path = Files.write(folder.resolve("receipt.png"), bytes);
        InputFile ofPath = InputFile.of(path);
        InputFile ofBytes = InputFile.of(bytes, "receipt.png", "image/png");
        InputFile ofFunction = InputFile.of("receipt.png", null, () -> Files.newInputStream(path));

        for (InputFile file : List.of(ofPath, ofBytes, ofFunction)) {
            assertEquals("receipt.png", file.getName());
            assertArrayEquals(bytes, read(file));
            assertArrayEquals(bytes, read(file));
        }
        assertNull(ofPath.getMediaType());
        assertEquals("image/png", ofBytes.getMediaType());
        assertNull(InputFile.of(bytes).getName());
        assertEquals("other.png", InputFile.of(path, "other.png", null).getName());
        assertThrows(IOException.class, () -> InputFile.of("x", null, () -> { throw new IOException("gone"); }).open());
    }

    @Test
    void aMessageHasItsTextAndItsFilesInOrder() {
        InputFile front = InputFile.of(new byte[] {1});
        InputFile back = InputFile.of("back", null, () -> new ByteArrayInputStream(new byte[] {2}));
        UserInput input = new UserInput("What do these say?", List.of(front, back));

        assertEquals("What do these say?", input.getText());
        assertSame(back, input.getFiles().get(1));
        assertEquals(List.of(), new UserInput("Hello").getFiles());
    }
}
