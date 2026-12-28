package dev.ryvn.kait.test

import org.junit.jupiter.api.io.TempDir
import java.io.StringWriter
import java.nio.file.Path
import javax.tools.ToolProvider
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a report asks a test in Java to add is given to the Java compiler as the report prints it. */
class JavaTestCodeTest {
    @Test
    fun `each form that a report prints compiles`(@TempDir dir: Path) {
        val source = dir.resolve("Printed.java").apply {
            writeText(
                """
                import dev.ryvn.kait.test.VerifyEffects;
                import java.time.Duration;
                import javax.sql.DataSource;

                class Printed {
                    interface Payments { String refund(String order, int cents) throws java.io.IOException; }

                    static class BookingDesk {
                        BookingDesk(DataSource database) {}
                        String request(String id) { return id; }
                    }

                    static DataSource newDatabase() throws java.sql.SQLException { return null; }

                    static void searches(Payments payments) {
                        ${JavaTestCode.appOnDatabase}
                            ${JavaTestCode.firstCall(VERIFY_EFFECTS)}
                            ${JavaTestCode.replay("stop-after@commit#1")}
                            ${JavaTestCode.keyLifetime}
                            ${JavaTestCode.invariant}
                            .run();
                        VerifyEffects.of(process -> ${JavaTestCode.wrappedCall}).run();
                    }
                }
                """.trimIndent(),
            )
        }
        val compiler = ToolProvider.getSystemJavaCompiler()
        val said = StringWriter()
        val options = listOf("-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", "$dir")
        val files = compiler.getStandardFileManager(null, null, null).use { manager ->
            compiler.getTask(said, manager, null, options, null, manager.getJavaFileObjects(source)).call()
        }
        assertTrue(files, "$said")
    }
}
