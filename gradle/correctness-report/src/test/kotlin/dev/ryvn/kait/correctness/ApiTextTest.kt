package dev.ryvn.kait.correctness

import java.io.File
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiTextTest {
    private val repository = File(System.getProperty("kait.repository"))
    private val root: File = Files.createTempDirectory("api-text").toFile()
    private val module = ApiModule("kait-demo", "1.2.3", published = true, purpose = "A demo.", brings = listOf("kait-api"))

    private fun write(path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs() }.writeText(text)

    private fun render(source: String): List<String> {
        write("kait-demo/src/main/kotlin/Demo.kt", "package demo\n\n$source\n")
        return apiText(root, module).substringAfter("package demo\n").lines().filter(String::isNotBlank)
    }

    private fun jar(name: String, text: String?, entry: String = apiTextEntry("kait-demo")): File = root.resolve(name).also { file ->
        JarOutputStream(file.outputStream()).use { jar ->
            jar.putNextEntry(JarEntry("other.txt"))
            jar.putNextEntry(JarEntry("META-INF/kait/"))
            if (text != null) {
                jar.putNextEntry(JarEntry(entry))
                jar.write(text.toByteArray())
            }
        }
    }

    @Test
    fun `kait-api shows a stable declaration unmarked and an experimental one marked`() {
        val lines = apiText(repository, ApiModule("kait-api", "1", true, "Contracts.", emptyList())).lines()
        fun declared(signature: String) = lines.single { signature in it.substringBefore("  // ") }
        assertFalse("[experimental]" in declared("var maxSteps: Int = 8"))
        assertFalse("[experimental]" in declared("class AgentBuilder<C>"))
        assertTrue(declared("class ToolApproval<Input, C>").startsWith("[experimental] "))
        assertTrue(declared("suspend fun <C, T> Agent<C>.runScope(context: C").startsWith("[experimental] "))
        assertTrue(declared("suspend fun admit(").trim().startsWith("[experimental] "), "a member can be experimental in a stable class")
    }

    @Test
    fun `the head names the module, the purpose, the opt-in and the docs of this version within the first screen`() {
        render("public class A")
        val head = apiText(root, module).toByteArray().take(1536).toByteArray().decodeToString()
        assertTrue(head.startsWith("kait-demo 1.2.3\nA demo.\nDependency: io.github.ryvn-dev:kait-demo:1.2.3\n"))
        assertContains(head, OPT_IN_FLAG)
        assertContains(head, "optIn.add(\"dev.ryvn.kait.ExperimentalKaitApi\")")
        assertContains(head, "/blob/v1.2.3/")
        assertContains(head, "package demo")
    }

    @Test
    fun `the same sources give the same text`() {
        render("/** One.\n * Two. */\npublic class A {\n    public val size: Int = 1\n}")
        val first = apiText(root, module)
        assertEquals(first, apiText(root, module))
        val source = root.resolve("kait-demo/src/main/kotlin/Demo.kt")
        source.writeText(source.readText().replace("\n", "\r\n"))
        assertEquals(first, apiText(root, module), "a checkout with Windows line ends gives the same bytes")
    }

    @Test
    fun `only public and protected declarations appear, with the first sentence of their KDoc`() {
        val lines = render(
            """
            /** Greets [name]. More detail. */
            public suspend fun greet(name: String = "a, (b", noinline block: (Int) -> Unit = { println("}") }): String =
                "x${'$'}{name}"
            internal fun hidden() {}
            private class Secret { public val leak: Int = 1 }
            public abstract class Box<T>(
                /** What it holds, e.g. a hat. */
                public val item: T,
                private val key: String,
            ) : Base<T>(key), Marker {
                protected abstract fun open(): T
                public var size: Int = 0
                    private set
                override fun toString(): String = "Box"
            }
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                """suspend fun greet(name: String = "a, (b", block: (Int) -> Unit = { println("}") }): String  // Greets name.""",
                "abstract class Box<T>(item: T, key: String) : Base<T>, Marker",
                "  val item: T  // What it holds, e.g. a hat.",
                "  protected abstract fun open(): T",
                "  val size: Int = 0",
            ),
            lines,
        )
    }

    @Test
    fun `an experimental class marks its members, and a class only Kait creates says so`() {
        val lines = render(
            """
            @ExperimentalKaitApi
            public class Handle internal constructor(
                /** Its id. */
                public val id: String,
            ) {
                public companion object { public const val MAX: Int = 3 }
            }
            public enum class Mode {
                /** Quick. */
                Fast,
                Slow;
                public val slow: Boolean get() = this == Slow
            }
            """.trimIndent(),
        )
        assertEquals(
            listOf(
                "[experimental] class Handle  // (no public constructor)",
                "  [experimental] val id: String  // Its id.",
                "  [experimental] companion object",
                "    [experimental] const val MAX: Int = 3",
                "enum class Mode",
                "  Fast  // Quick.",
                "  Slow",
                "  val slow: Boolean",
            ),
            lines,
        )
    }

    @Test
    fun `a jar without the file, with an empty or a stale one, is a problem`() {
        render("public class A")
        write("kait-demo/api/kait-demo.api", "public final class demo/A {\n\tpublic fun <init> ()V\n}\n")
        fun problems(vararg jars: File) = checkApiText(root, listOf("kait-demo|1.2.3|true|A demo.|kait-api|${jars.joinToString(";")}")).problems
        val current = apiText(root, module)
        assertEquals(emptyList(), problems(jar("a.jar", current), jar("a-sources.jar", current)))
        assertContains(problems(jar("a.jar", current), jar("a-sources.jar", null)).single(), "a-sources.jar has no META-INF/kait/kait-demo.api.txt")
        assertContains(problems(jar("a.jar", "")).single(), "is empty")
        assertContains(problems(jar("a.jar", current.replace("1.2.3", "1.2.2"))).single(), "is not what the sources give now")
        assertContains(problems(root.resolve("gone.jar")).single(), "is not built")
    }

    @Test
    fun `two modules whose jars share a path under META-INF kait are a problem that names both and the path`() {
        val shared = "META-INF/kait/api.txt"
        val one = listOf(jar("one.jar", "1", shared), jar("one-sources.jar", "1", shared))
        assertEquals(
            listOf("$shared is in the jars of kait-one and kait-two: one jar made of them keeps a single copy. Put the module's name in the path."),
            sharedPaths(mapOf("kait-one" to one, "kait-two" to listOf(jar("two.jar", "2", shared)))),
        )
        assertEquals(emptyList(), sharedPaths(mapOf("kait-one" to one)), "a module's own jar and sources jar hold the same file")
        val own = mapOf("kait-one" to listOf(jar("1.jar", "1", apiTextEntry("kait-one"))), "kait-two" to listOf(jar("2.jar", "2", apiTextEntry("kait-two"))))
        assertEquals(emptyList(), sharedPaths(own))
    }

    @Test
    fun `a declaration only one of the sources and the API dump has is a problem`() {
        val dump = "public final class demo/A {\n\tpublic fun <init> ()V\n\tpublic final fun getSize ()I\n}\n"
        fun problems(source: String) = dumpProblems(dump, listOf(publicApi("package demo\n\n$source")))
        assertEquals(emptyList(), problems("public class A {\n    public val size: Int = 1\n}\n"))
        assertContains(problems("public class A\n").single(), "the API dump has demo.A.getSize")
        assertContains(problems("public class A {\n    public val size: Int = 1\n    public fun go() {}\n}\n").single(), "the API text shows demo.A.go")
        assertContains(problems("public class A {\n    public val size: Int = 1\n}\npublic class B\n").single(), "the API text shows demo.B")
    }
}
