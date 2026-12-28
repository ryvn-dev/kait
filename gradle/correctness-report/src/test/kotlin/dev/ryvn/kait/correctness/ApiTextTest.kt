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
    fun `kait-api lists the names of read steps, turn-wide rules and their failures from the sources alone`() {
        val lines = apiText(repository, ApiModule("kait-api", "1", true, "Contracts.", emptyList())).lines().map { it.substringBefore("  // ") }
        fun members(owner: String) = lines.dropWhile { it != owner }.drop(1).takeWhile { it.startsWith("  ") }.map(String::trim)
        fun assertListed(expected: List<String>, held: List<String>) = assertEquals(emptyList(), expected - held.toSet())

        assertListed(
            listOf(
                "[experimental] open suspend fun <T> readStep(id: String, version: Int, boundTo: JsonElement, serializer: KSerializer<T>, " +
                    "retry: ToolRetryPolicy = ToolRetryPolicy.Never, block: suspend KaitRunScope<C>.() -> T): T",
                "[experimental] suspend fun <reified T> readStep(id: String, version: Int, boundTo: JsonElement, " +
                    "retry: ToolRetryPolicy = ToolRetryPolicy.Never, block: suspend KaitRunScope<C>.() -> T): T",
                "[experimental] suspend fun <reified T> readStep(id: String, version: Int, boundTo: String, " +
                    "retry: ToolRetryPolicy = ToolRetryPolicy.Never, block: suspend KaitRunScope<C>.() -> T): T",
            ),
            members("[experimental] abstract class KaitRunScope<C>()"),
        )
        assertEquals(
            listOf("transient(error: Throwable)", "keepsTurn(error: Throwable)", "resumeMayPass(code: String)").map { "[experimental] fun $it: Boolean" },
            members("[experimental] object FailureRules"),
        )
        val approval = "[experimental] fun <Input> requireApproval(principal: (Input, C) -> String, tenant: (Input, C) -> String, " +
            "domainVersion: (Input, C) -> String, approvers: suspend (approval: ApprovalRecord, decidedBy: String) -> Boolean, " +
            "expiresIn: Duration, lease: Duration? = null, editable: Boolean = false, "
        assertListed(
            listOf(
                "${approval}onlyWhen: suspend (Input, C) -> Boolean): ToolApproval<Input, C>",
                "${approval}because: (input: Input, earlier: List<Input>) -> String, " +
                    "onlyWhen: suspend (input: Input, context: C, earlier: List<Input>) -> Boolean): ToolApproval<Input, C>",
            ),
            members("class ToolsBuilder<C>()"),
        )
        assertListed(listOf("[experimental] val because: String?"), members("[experimental] class PendingApproval"))
        assertListed(
            listOf(
                "class KaitConfigurationException(code: String, message: String, cause: Throwable? = null) : KaitException",
                "[experimental] class ReadStepNotStoredException(runId: String, step: StepKey, cause: Throwable) : KaitException",
                "[experimental] class ReadStepFailedException(runId: String, step: StepKey, failure: ReadStepFailure, recordedMessage: String) : KaitException",
            ),
            lines,
        )
    }

    @Test
    fun `kait-core lists the call limit over all tools and the one over a single tool`() {
        val lines = apiText(repository, ApiModule("kait-core", "1", true, "Runtime.", listOf("kait-api"))).lines()
        assertEquals(
            listOf(
                "fun <C> toolCallLimitMiddleware(maxToolCalls: Int): AgentMiddleware<C>",
                "[experimental] fun <C> toolCallLimitMiddleware(tool: String, maxToolCalls: Int): AgentMiddleware<C>",
                "[experimental] fun <C> toolCallLimitMiddleware(tool: String, maxToolCalls: Int, because: String?): AgentMiddleware<C>",
            ),
            lines.filter { " toolCallLimitMiddleware(" in it.substringBefore("  // ") }.map { it.substringBefore("  // ") },
        )
        assertTrue(lines.any { "  // toolCallLimitMiddleware for the calls of tool alone" in it }, "a summary keeps the case of a name it starts with")
    }

    @Test
    fun `a summary keeps the case of a name it starts with and capitalises a word`() {
        assertEquals("toolLimit for one tool.", summary("Experimental: [toolLimit] for one tool."))
        assertEquals("`limit` of a tool.", summary("Experimental: `limit` of a tool."))
        assertEquals("Hold the text.", summary("Experimental: hold the text."))
    }

    @Test
    fun `a new class is listed from its source, and an API dump that has it alone is a problem`() {
        val contract = "@ExperimentalKaitApi\npublic class Contract<Input, C>(\n    public val name: String,\n    public val approve: (suspend (Input, C) -> Boolean)? = null,\n)"
        assertEquals(
            listOf(
                "[experimental] class Contract<Input, C>(name: String, approve: (suspend (Input, C) -> Boolean)? = null)",
                "  [experimental] val name: String",
                "  [experimental] val approve: (suspend (Input, C) -> Boolean)?",
            ),
            render(contract),
        )
        val dump = "public final class demo/Contract {\n\tpublic final fun getName ()Ljava/lang/String;\n}\n"
        assertContains(dumpProblems(dump, listOf(publicApi("package demo\n"))).single(), "the API dump has demo.Contract")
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
    fun `a class may have what it inherits from an interface of a module it brings in, and of no other`() {
        render("public class A : Base")
        write("kait-base/src/main/kotlin/Base.kt", "package base\n\npublic interface Base {\n    public fun go() {}\n}\n")
        fun problems(brings: String, member: String): List<String> {
            write("kait-demo/api/kait-demo.api", "public final class demo/A : base/Base {\n\tpublic fun <init> ()V\n\tpublic fun $member ()V\n}\n")
            val demo = ApiModule("kait-demo", "1.2.3", true, "A demo.", listOf(brings))
            return checkApiText(root, listOf("kait-demo|1.2.3|true|A demo.|$brings|${jar("a.jar", apiText(root, demo))}")).problems
        }
        assertEquals(emptyList(), problems("kait-base", "go"))
        assertContains(problems("kait-base", "stop").single(), "the API dump has demo.A.stop")
        assertContains(problems("kait-api", "go").single(), "the API dump has demo.A.go")
    }

    @Test
    fun `a member that only an interface the class does not implement has is a problem`() {
        val source = "package demo\n\npublic interface Goes {\n    public fun go() {}\n}\n\npublic interface Stops {\n    public fun stop() {}\n}\n\n" +
            "public interface GoesFar : Goes\n\npublic open class Walker(public val steps: Map<String, Int>) : GoesFar\n\npublic class A : Goes\n\npublic class B : Walker(emptyMap())\n"
        fun problems(of: String, member: String): List<String> {
            val dump = "public final class demo/A : demo/Goes {\n\tpublic fun <init> ()V\n" + (if (of == "A") "\tpublic fun $member ()V\n" else "") + "}\n" +
                "public final class demo/B : demo/Walker {\n\tpublic fun <init> ()V\n" + (if (of == "B") "\tpublic fun $member ()V\n" else "") + "}\n" +
                "public abstract interface class demo/Goes {\n\tpublic fun go ()V\n}\npublic abstract interface class demo/GoesFar : demo/Goes {\n}\n" +
                "public abstract interface class demo/Stops {\n\tpublic fun stop ()V\n}\n" +
                "public class demo/Walker : demo/GoesFar {\n\tpublic fun <init> (Ljava/util/Map;)V\n\tpublic final fun getSteps ()Ljava/util/Map;\n}\n"
            return dumpProblems(dump, listOf(publicApi(source)))
        }

        assertEquals(emptyList(), problems("A", "go"))
        assertEquals(listOf("the API dump has demo.A.stop, which the API text does not show."), problems("A", "stop"))
        assertEquals(emptyList(), problems("B", "go"), "through a class and an interface above it")
        assertEquals(listOf("the API dump has demo.B.stop, which the API text does not show."), problems("B", "stop"))
    }

    @Test
    fun `the supertypes of a signature are the names after its header, not a colon inside its brackets`() {
        assertEquals(listOf("Base", "Other", "Key"), supertypeNames("class A<T : Any>(n: Map<String, Int> = emptyMap()) : Base<T>(n), demo.Other, CoroutineContext.Key<A>"))
        assertEquals(emptyList(), supertypeNames("class A(n: Int)"))
        assertEquals(listOf("Goes"), supertypeNames("interface GoesFar : Goes"))
    }

    @Test
    fun `an overload the text does not show is a problem, although another function has its name`() {
        val dump = "public final class demo/A {\n\tpublic fun <init> ()V\n\tpublic final fun go ()V\n\tpublic final fun go (I)V\n" +
            "\tpublic static synthetic fun go\$default (Ldemo/A;IILjava/lang/Object;)V\n}\n" +
            "public final class demo/DemoKt {\n\tpublic static final fun run ()V\n\tpublic static final fun run (I)V\n}\n"
        fun problems(member: String, function: String) = dumpProblems(
            dump,
            listOf(publicApi("package demo\n\npublic class A {\n    public fun go() {}\n$member}\n\npublic fun run() {}\n$function")),
        )
        val member = "    public fun go(times: Int = 1) {}\n"
        val function = "public fun run(times: Int) {}\n"

        assertEquals(emptyList(), problems(member, function))
        assertEquals(listOf("the API dump has 2 functions demo.A.go, of which the API text shows 1."), problems("", function))
        assertEquals(listOf("the API dump has 2 functions demo.run, of which the API text shows 1."), problems(member, ""))
        val reified = "    public inline fun <reified T> go(value: T) {}\n"
        assertEquals(1, problems(reified, function).size, "a function with a reified type is not in the dump, so it does not stand for one that is")
        assertEquals(emptyList(), problems("    @PublishedApi internal fun go(times: Int) {}\n", function), "a name the text leaves out on purpose")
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
