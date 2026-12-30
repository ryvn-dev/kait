package dev.ryvn.kait.correctness

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DocsChecksTest {
    private val root: File = Files.createTempDirectory("docs-checks").toFile()

    private fun write(path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs() }.writeText(text)

    private fun entry(title: String, level: String, tests: String = "`GateTest`", guarantee: String = "It holds.", outside: String = "The rest.") =
        "### $title\n\n**Guarantee.** $guarantee\n\n**Enforcement boundary.** `Gate.kt`.\n\n" +
            "**Verification boundary.** $tests.\n\n**Evidence level.** $level\n\n**Outside the guarantee.** $outside\n\n"

    private fun guarantees(vararg entries: String) =
        write(GUARANTEES_PAGE, "# Guarantees\n\n## Tool calls\n\n${entries.joinToString("")}## Trusted boundaries\n\nNone.\n")

    private fun result(name: String, tests: Int, skipped: Int = 0, failures: Int = 0) = write(
        "kait-core/build/test-results/test/TEST-demo.$name.xml",
        """<testsuite name="demo.$name" tests="$tests" skipped="$skipped" failures="$failures" errors="0"></testsuite>""",
    )

    private fun testSource(name: String, text: String = "class $name {\n}\n") = write("kait-core/src/test/kotlin/$name.kt", text)

    private fun CheckOutcome.single(): String {
        assertEquals(1, problems.size, problems.joinToString("\n"))
        return problems.single()
    }

    @Test
    fun `a guarantee whose test class ran passes`() {
        guarantees(entry("A", "Tested."))
        testSource("GateTest")
        result("GateTest", tests = 3)
        assertEquals(emptyList(), checkGuarantees(root).problems)
        assertContains(checkGuarantees(root).summary, "1 test classes, all run in the last test results;")
    }

    @Test
    fun `a named test class that is gone, never ran, skipped or failed is a problem`() {
        guarantees(entry("A", "Tested."))
        assertContains(checkGuarantees(root).single(), "GateTest does not exist")
        testSource("GateTest")
        assertContains(checkGuarantees(root).single(), "GateTest has no test results")
        result("GateTest", tests = 0)
        assertContains(checkGuarantees(root).problems.first(), "GateTest ran no test")
        result("GateTest", tests = 3, skipped = 1)
        assertContains(checkGuarantees(root).single(), "GateTest skipped 1 of 3")
        result("GateTest", tests = 3, failures = 1)
        assertContains(checkGuarantees(root).single(), "GateTest failed 1 of 3")
    }

    @Test
    fun `a contract counts the results of the classes that extend it and Postgres ones may be skipped`() {
        guarantees(entry("A", "Tested.", tests = "`StoreContract`"))
        testSource("StoreContract", "abstract class StoreContract {\n}\n")
        testSource("JdbcStoreContract", "abstract class JdbcStoreContract(\n    private val name: String,\n) : StoreContract() {\n}\n")
        testSource("PostgresStoreTest", "class PostgresStoreTest : JdbcStoreContract(\"p\")\n\nclass SqliteStoreTest : JdbcStoreContract(\"s\")\n")
        assertContains(checkGuarantees(root).single(), "StoreContract has no test results")
        result("PostgresStoreTest", tests = 4, skipped = 4)
        assertContains(checkGuarantees(root).single(), "none of its test classes ran a test")
        result("SqliteStoreTest", tests = 4)
        assertEquals(emptyList(), checkGuarantees(root).problems)
        assertContains(checkGuarantees(root).summary, "except Postgres classes that skipped tests: 1 (set KAIT_TEST_POSTGRES_URL")
        result("SqliteStoreTest", tests = 4, skipped = 1)
        assertContains(checkGuarantees(root).single(), "SqliteStoreTest skipped 1 of 4")
    }

    @Test
    fun `the evidence level names exactly the premises the text rests on`() {
        fun problems(level: String, guarantee: String = "It holds.", outside: String = "The rest.") =
            guaranteeEntries("\n## Tool calls\n\n" + entry("A", level, guarantee = guarantee, outside = outside)).single().let(::levelProblems)

        val premises = mapOf(
            "store compare-and-set" to "`startStep()` is a compare-and-set.",
            "store clock" to "It expires on the store's time.",
            "authenticated principal" to "It is bound to the principal.",
            "cancellation stops the effect" to "The handler is cancelled.",
            "idempotent downstream" to "The other system drops the repeat.",
            "MCP server honours the key" to "An MCP server reads the key.",
        )
        assertEquals(Premise.entries.map { it.label }, premises.keys.toList())
        for ((premise, text) in premises) {
            assertContains(problems("Tested.", guarantee = text).single(), "rests on '$premise'")
            assertContains(problems("Tested.", outside = text).single(), "rests on '$premise'")
            assertEquals(emptyList(), problems("Tested; rests on: $premise.", guarantee = text))
            assertContains(problems("Tested; rests on: $premise.").single(), "nothing in the text says how")
        }
        assertEquals(emptyList(), problems("Tested; rests on: store compare-and-set,\nstore clock. Also modelled.", "`saveRun()` on the store's time."))
        assertContains(problems("Tested; rests on: luck.").single(), "not a premise")
        assertContains(problems("Mostly tested.").single(), "must start with")
    }

    private fun threatModel(guarantees: String, bugs: String, holes: String = "- A hole ([limits](limitations.md#limits)).") = write(
        THREAT_MODEL_PAGE,
        "# Threat model\n\n## What the runtime guarantees\n\n$guarantees\n\n## Known holes\n\n$holes\n\n## Known bugs\n\n$bugs\n",
    )

    @Test
    fun `the threat model lists every guarantee and every pinned behaviour`() {
        guarantees(entry("First one", "Tested."), entry("Second `one`", "Tested."))
        testSource("OddTest", "class OddTest {\n    @Test\n    fun `current behaviour - odd`() = Unit\n}\n")
        val both = "- [First one](guarantees.md#first-one)\n- [Second `one`](guarantees.md#second-one)"
        val odd = "- `current behaviour - odd` in\n  `OddTest.kt`: it is odd."
        threatModel(both, odd)
        assertEquals(emptyList(), checkThreatModel(root).problems)

        threatModel("- [First one](guarantees.md#first-one)", odd)
        assertContains(checkThreatModel(root).single(), "'Second `one`' of docs/guarantees.md is not listed")
        threatModel(both.lines().reversed().joinToString("\n"), odd)
        assertContains(checkThreatModel(root).single(), "in the order of")
        threatModel(both.replace("#first-one", "#second-one"), odd)
        assertContains(checkThreatModel(root).single(), "instead of #first-one")
        threatModel(both, "$odd\n- `current behaviour - gone` in `OddTest.kt`.")
        assertContains(checkThreatModel(root).single(), "a test that does not exist: OddTest.kt: current behaviour - gone")
        threatModel(both, odd, holes = "- A hole.")
        assertContains(checkThreatModel(root).single(), "links no section of limitations.md")

        threatModel(both, odd)
        testSource("EvenTest", "class EvenTest {\n    @Test fun `current behaviour - even`() = Unit\n}\n")
        assertContains(checkThreatModel(root).single(), "does not list: EvenTest.kt: current behaviour - even")
    }

    private fun disabledTests(vararg entries: String, heading: String = "### Disabled tests") = write(
        COVERAGE_LEDGER_PAGE,
        "# Coverage ledger\n\n## Known gaps\n\n- `NotATest.kt`: `a gap`.\n\n$heading\n\nEvery one:\n\n${entries.joinToString("\n")}\n\n## After\n\n- More.\n",
    )

    @Test
    fun `the ledger lists every disabled test and no other`() {
        testSource("OddTest", "class OddTest {\n    @Test\n    @Ignore(\"Not yet.\")\n    fun `it is odd`() = Unit\n\n    @Test\n    fun `it runs`() = Unit\n}\n")
        val odd = "- `OddTest.kt`:\n  `it is odd`. Not yet."
        disabledTests(odd)
        assertEquals(emptyList(), checkDisabledTests(root).problems)
        assertContains(checkDisabledTests(root).summary, "1 test")

        disabledTests("None.")
        assertContains(checkDisabledTests(root).single(), "does not list a disabled test: OddTest.kt: it is odd (kait-core/src/test/kotlin/OddTest.kt)")
        disabledTests(odd, "- `OddTest.kt`: `it runs`. Not yet.")
        assertContains(checkDisabledTests(root).single(), "lists a test that no @Ignore marks: OddTest.kt: it runs")
        disabledTests(odd, odd)
        assertContains(checkDisabledTests(root).single(), "lists a test that no @Ignore marks: OddTest.kt: it is odd")
        disabledTests(odd, "- A test of `OddTest`.")
        assertContains(checkDisabledTests(root).single(), "'A test of `OddTest`.' must start with the file and the name of the test")
        disabledTests(odd, heading = "### Skipped tests")
        assertTrue(checkDisabledTests(root).problems.any { "has no '### Disabled tests'" in it })
    }

    @Test
    fun `a disabled test is found by its annotation, in Kotlin and in Java`() {
        testSource(
            "ManyTest",
            """
            /** Remove the @Ignore of a test when it passes. */
            class ManyTest {
                // @Ignore fun commented() = Unit
                private val text = "remove the @Ignore"

                @Ignore @Test fun oneLine() = Unit

                @kotlin.test.Ignore("a ) in the reason, and a fun name()")
                @Suppress("unused") @Test
                internal fun <T> `the run's name`() = Unit

                @Ignored fun notDisabled() = Unit
            }

            @Disabled
            class WholeTest
            """.trimIndent(),
        )
        write(
            "kait-core/src/test/java/JavaTest.java",
            "class JavaTest {\n    @Disabled(\"Not yet.\")\n    @Test\n    void inJava() {\n    }\n\n    @Test\n    void runs() {\n    }\n}\n",
        )
        write("kait-core/build/generated/CopyTest.kt", "@Ignore fun copied() = Unit\n")
        assertEquals(
            listOf("JavaTest.java: inJava", "ManyTest.kt: oneLine", "ManyTest.kt: the run's name", "ManyTest.kt: WholeTest"),
            disabledTests(root).map { it.name },
        )
    }

    private val graph = ModuleGraph.parse("kait-core=kait-api;kait-api=;kait=kait-core")

    private fun architecture(block: String, row: String = "| gate | `check()` | [`Gate.kt`](../Gate.kt) |") = write(
        ARCHITECTURE_PAGE,
        "# Architecture\n\n<!-- module-graph:start -->\n$block\n<!-- module-graph:end -->\n\n## One approved write\n\n" +
            "```mermaid\nsequenceDiagram\n    Loop->>Gate: check()\n```\n\n| Step | Function | File |\n|---|---|---|\n$row\n",
    )

    @Test
    fun `the module graph is rendered from the build and a stale page is a problem until it is updated`() {
        write("gradle/modules.txt", "# comment\nkait published stable\nkait-api published stable\nkait-core unpublished experimental\n")
        write("Gate.kt", "internal fun check() = Unit\n")
        architecture("```mermaid\nflowchart TD\n```")
        assertContains(checkArchitecture(root, graph).single(), "./gradlew updateArchitecture")
        assertEquals(emptyList(), updateArchitecture(root, graph).problems)
        assertEquals(emptyList(), checkArchitecture(root, graph).problems)
        assertContains(
            root.resolve(ARCHITECTURE_PAGE).readText(),
            """
            flowchart TD
                kait["kait"]
                kait_api["kait-api"]
                kait_core["kait-core<br/>experimental, unpublished"]
                kait --> kait_core
                kait_core --> kait_api
            """.trimIndent(),
        )
        assertContains(checkArchitecture(root, ModuleGraph.parse("kait-api=")).single(), "stale")
    }

    @Test
    fun `a sequence that names a function no linked file declares is a problem`() {
        write("gradle/modules.txt", "kait published stable\nkait-api published stable\nkait-core published stable\n")
        write("Gate.kt", "internal fun renamed() = Unit\n")
        architecture("```mermaid\n```")
        updateArchitecture(root, graph)
        assertContains(checkArchitecture(root, graph).single(), "check(), which Gate.kt does not declare")
        write("Gate.kt", "internal fun check() = Unit\n")
        architecture("```mermaid\n```", row = "| gate | none | |")
        updateArchitecture(root, graph)
        assertContains(checkArchitecture(root, graph).single(), "draws check()")
    }

    @Test
    fun `an overclaim is found across a line break unless the allow list holds its sentence`() {
        write("README.md", "# Kait\n\nIt names every\nguarantee. Nothing is proven.\n")
        write("docs/guide/a.md", "It is unproven.\n")
        val found = checkOverclaims(root).problems
        assertEquals(2, found.size, found.joinToString("\n"))
        assertTrue(found.any { it.startsWith("README.md:3: \"every guarantee\"") }, found.joinToString("\n"))
        assertTrue(found.any { it.startsWith("README.md:4: \"proven\"") }, found.joinToString("\n"))

        write(OVERCLAIMS_ALLOWED, "# why\nREADME.md: Nothing is proven\n")
        assertContains(checkOverclaims(root).single(), "every guarantee")
        write("README.md", "# Kait\n")
        assertContains(checkOverclaims(root).single(), "permits nothing")
    }

    @Test
    fun `an overclaim in the README of an example or in the KDoc of a module is found`() {
        write("examples/shop/README.md", "# Shop\n\nA test kit for proving the boundary holds.\n")
        write("kait-api/src/main/kotlin/Store.kt", "/**\n * Holds every\n * guarantee. Prove it with a test.\n */\npublic interface Store\n")
        write("kait-api/src/test/kotlin/StoreTest.kt", "// Says that it is proven.\n")
        assertEquals(
            listOf("examples/shop/README.md:3: \"proving\"", "kait-api/src/main/kotlin/Store.kt:3: \"prove\"", "kait-api/src/main/kotlin/Store.kt:2: \"every guarantee\""),
            checkOverclaims(root).problems.map { it.substringBefore(" claims") },
        )
    }

    private fun firstScreen(page: String) = write("page.md", page).let { checkFirstScreen(root, listOf("page.md")) }

    @Test
    fun `a page that opens with its rules passes and is named`() {
        val outcome = firstScreen("# Page\n\n$FIRST_SCREEN_START\n- A write runs once.\n$FIRST_SCREEN_END\n\nMore.\n")
        assertEquals(emptyList(), outcome.problems)
        assertContains(outcome.summary, "page.md")
    }

    @Test
    fun `a rules block that is missing, repeated, turned round, empty or only links is a problem`() {
        assertContains(checkFirstScreen(root, listOf("page.md")).single(), "does not exist")
        assertContains(firstScreen("# Page\n\n- A rule.\n").single(), "exactly one")
        val block = "$FIRST_SCREEN_START\n- A rule.\n$FIRST_SCREEN_END\n"
        assertContains(firstScreen(block + block).single(), "exactly one")
        assertContains(firstScreen("$FIRST_SCREEN_END\n- A rule.\n$FIRST_SCREEN_START\n").single(), "exactly one")
        assertContains(firstScreen("$FIRST_SCREEN_START\n\n$FIRST_SCREEN_END\n").single(), "no rule")
        assertContains(firstScreen("$FIRST_SCREEN_START\n- [Tools](tools.md)\n$FIRST_SCREEN_END\n").single(), "no rule")
    }

    @Test
    fun `the rules block ends within the first 1536 bytes, not characters`() {
        fun page(filler: String) = "$filler\n$FIRST_SCREEN_START\n- A rule.\n$FIRST_SCREEN_END\n"
        val room = FIRST_SCREEN_BYTES - page("").trimEnd().toByteArray().size
        assertEquals(emptyList(), firstScreen(page("x".repeat(room))).problems)
        assertContains(firstScreen(page("x".repeat(room + 1))).single(), "ends at byte 1537")
        assertContains(firstScreen(page("x".repeat(room - 1) + "\u00e9")).single(), "ends at byte 1537")
    }

    private fun storedFormats(less: Int = 0) = checkStoredFormats(
        root,
        listOf(StoredFormat("the turn format", "Turns.kt", Regex("FORMAT = (\\d+)"), Regex("turn format (\\d+)"), listOf("docs/turns.md"), less)),
    )

    @Test
    fun `a page that states another number than the code is a problem, over a line break and on a page that need not state it`() {
        write("Turns.kt", "const val FORMAT = 6")
        write("docs/turns.md", "Stored in turn\nformat 6.")
        write("docs/other.md", "Nothing of it.")
        write("CHANGELOG.md", "It was turn format 4.")
        assertEquals(emptyList(), storedFormats().problems)
        assertContains(storedFormats(less = 1).single(), "docs/turns.md: says \"turn format 6\", and the turn format is 5")

        write("docs/other.md", "Stored in turn format 5.")
        assertContains(storedFormats().single(), "docs/other.md: says \"turn format 5\", and the turn format is 6 (Turns.kt)")
    }

    @Test
    fun `a page that no longer states the number, or code that no longer has it, is a problem`() {
        write("Turns.kt", "const val FORMAT = 6")
        assertContains(storedFormats().single(), "docs/turns.md: does not exist")
        write("docs/turns.md", "Stored in format 6.")
        assertContains(storedFormats().single(), "docs/turns.md: does not state the turn format, 6")
        write("Turns.kt", "const val TURN = 6")
        assertContains(storedFormats().single(), "Turns.kt: has the turn format 0 times")
    }

    private val api = "kait-api/src/main/kotlin/dev/ryvn/kait"

    /** Every function and page the check reads, with [kdoc] on `writeTool` and [page] in the guide. */
    private fun writeAdvice(kdoc: String = "Unknown? Then unknown (KAIT-E123).\n * $SEARCH_ADVICE", page: String = SEARCH_ADVICE): CheckOutcome {
        val all = "/** Its outcome may be unknown: KAIT-E123 or KAIT-E126.\n * $SEARCH_ADVICE */"
        write(
            "$api/Tools.kt",
            "class Tools<C> {\n    /**\n * $kdoc\n */\n    @OptIn(Some::class)\n    @Experimental\n    public inline fun <reified Input> writeTool(\n" +
                "        name: String,\n    ) = Unit\n\n    $all\n    public fun <Input> requireApproval() = Unit\n    $all\n    public fun <Input> limitTotal() = Unit\n}\n",
        )
        write("$api/RunScope.kt", "class Scope {\n    $all\n    public abstract suspend fun <T> durableStep(id: String)\n}\n")
        write(
            "$api/AgentTurns.kt",
            "$all\npublic suspend fun <C> Agent<C>.start() = Unit\n$all\npublic suspend fun SimpleAgent.resume() = Unit\ninternal fun start() = Unit\n",
        )
        write("docs/guide/tools.md", "# Tools\n\n## A write tool\n\n$page\n\n## More\n")
        write("docs/guide/approval.md", "# Approval\n\n[`verifyWrites`](verify.md) in `kait-test` searches\nthis write under stops, lost replies and repeats.\n\n## Start\n")
        write("docs/errors.md", "# Errors\n\n### KAIT-E123\n\n$SEARCH_ADVICE\n\n### KAIT-E124\n")
        write("llms.txt", "$FIRST_SCREEN_START\n- $SEARCH_ADVICE\n$FIRST_SCREEN_END\n")
        return checkWriteAdvice(root)
    }

    @Test
    fun `a function that declares a write names its unknown outcome and its search in the first three KDoc lines`() {
        assertEquals(emptyList(), writeAdvice().problems)
        assertContains(writeAdvice().summary, "6 functions")
        val late = writeAdvice(kdoc = "Unknown? Then unknown (KAIT-E123).\n *\n * More.\n * $SEARCH_ADVICE").single()
        assertContains(late, "Tools.kt:10: the first 3 KDoc lines of writeTool do not say \"$SEARCH_ADVICE\"")
        assertContains(writeAdvice(kdoc = "A write.\n * $SEARCH_ADVICE").single(), "do not say \"unknown\" and \"KAIT-E123\"")
    }

    @Test
    fun `a page that shows a write and does not name the search, or a function that is gone, is a problem`() {
        assertContains(writeAdvice(page = "Test it.").single(), "docs/guide/tools.md, \"A write tool\": does not say")
        write("$api/Tools.kt", "class Tools")
        assertContains(checkWriteAdvice(root).problems, "$api/Tools.kt: has no public function called limitTotal.")
    }

    @Test
    fun `the guarantees page and llms txt are always checked`() {
        assertTrue(firstScreenPages.containsAll(listOf(GUARANTEES_PAGE, "llms.txt")))
    }
}
