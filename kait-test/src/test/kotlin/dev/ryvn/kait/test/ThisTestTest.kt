package dev.ryvn.kait.test

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** The command of a report is one of the build that the test belongs to. */
class ThisTestTest {
    @TempDir
    lateinit var root: Path

    private fun folder(name: String, vararg files: String): Path = root.resolve(name).createDirectories().also { folder ->
        files.forEach { folder.resolve(it).createFile() }
    }

    private fun command(folder: Path, method: String? = "cancels", type: String? = "DeskTest", gradle: Boolean = false) =
        ThisTest(type, method, folder, gradle).commandWith("KEY", "\"value\"")

    @Test
    fun `a build of Gradle gets its command with the wrapper and the folder of the module`() {
        root.resolve("gradlew").createFile()
        assertEquals("KEY=\"value\" ./gradlew -p desk test --rerun --tests \"DeskTest.cancels\"", command(folder("desk", "build.gradle.kts")))
        root.resolve("build.gradle").createFile()
        assertEquals("KEY=\"value\" ./gradlew test --rerun --tests \"DeskTest.cancels\"", command(root))
    }

    @Test
    fun `a build of Maven gets its own`() {
        assertEquals("KEY=\"value\" mvn test -Dtest=\"DeskTest#cancels\"", command(folder("desk", "pom.xml")))
        root.resolve("mvnw").createFile()
        assertEquals("KEY=\"value\" ./mvnw -f desk test -Dtest=\"DeskTest#cancels\"", command(root.resolve("desk")))
    }

    @Test
    fun `where the files of both are the one that runs the test counts`() {
        val both = folder("both", "pom.xml", "build.gradle")
        assertEquals("KEY=\"value\" mvn test -Dtest=\"DeskTest#cancels\"", command(both))
        assertEquals("KEY=\"value\" gradle test --rerun --tests \"DeskTest.cancels\"", command(both, gradle = true))
    }

    @Test
    fun `where no build is known it is said in words`() {
        val none = folder("none")
        assertEquals("set KEY=\"value\" in the environment of the test \"DeskTest.cancels\" and run no other test with it", command(none))
        assertEquals("set KEY=\"value\" in the environment of this test and run no other test with it", command(none, null, null))
    }

    @Test
    fun `a name that a shell or the build would read otherwise is still found`() {
        val maven = folder("maven", "pom.xml")
        val gradle = folder("gradle", "build.gradle.kts")
        assertEquals("KEY=\"value\" mvn test -Dtest=\"DeskTest#a*guest*who*asks*again\"", command(maven, "a guest, who asks again"))
        assertEquals("KEY=\"value\" gradle test --rerun --tests \"DeskTest.costs *5, or more\"", command(gradle, "costs $5, or more"))
        assertEquals("KEY=\"value\" gradle test --rerun --tests 'DeskTest\$Late.cancels'", command(gradle, type = "DeskTest\$Late"))
        assertEquals("KEY=\"value\" gradle test --rerun --tests \"<this test>\"", command(gradle, null, null))
    }

    @Test
    fun `the test that runs is found by its annotation`() {
        assertEquals(
            "KEY=\"value\" ./gradlew -p kait-test test --rerun --tests \"ThisTestTest.the test that runs is found by its annotation\"",
            listOf(1).map { ThisTest.here() }.single().commandWith("KEY", "\"value\""),
        )
    }
}
