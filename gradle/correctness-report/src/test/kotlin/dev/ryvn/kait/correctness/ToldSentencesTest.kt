package dev.ryvn.kait.correctness

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ToldSentencesTest {
    private val root: File = Files.createTempDirectory("told-sentences").toFile().apply { resolve("gradle").mkdir() }
    private val tool = "kait-demo/src/main/kotlin/Tool.kt"
    private val report = "kait-demo/src/main/kotlin/Report.kt"
    private var places: List<ToldPlace> = emptyList()
    private var exempt: List<ToldPlace> = emptyList()

    private fun write(path: String, text: String) = root.resolve(path).apply { parentFile.mkdirs() }.writeText(text)

    private fun check() = checkToldSentences(root, places, exempt).problems

    private fun update() = assertEquals(emptyList(), updateToldSentences(root, places, exempt).problems)

    private fun lines() = root.resolve(TOLD_SENTENCES).readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun ids() = lines().map { it.substringBefore(' ') }

    @Test
    fun `a text in a tool's error needs a line, and a changed one a new line`() {
        write(tool, "fun fail(id: String): Nothing =\n    throw ToolException(\"pay\", \"No order \$id. \" + \"Ask for the id.\")\n")
        val missing = check()
        assertContains(missing.first(), "$tool:2: a text for the model has no line, demo/Tool.fail: \"No order {}. Ask for the id.\"")
        assertContains(missing.last(), "./gradlew updateToldSentences")

        update()
        assertEquals(emptyList(), check())
        write(tool, "fun fail(id: String): Nothing =\n    throw ToolException(\"pay\", \"No order \$id. \" + \"Ask for an id.\")\n")
        assertContains(check().first(), "the text demo/Tool.fail changed and its line did not")
    }

    @Test
    fun `a text split over other lines or with another value in it is the same text`() {
        write(tool, "fun fail(id: String): Nothing =\n    throw ToolException(\"pay\", \"No order \$id. \" + \"Ask for the id.\")\n")
        update()
        write(tool, "fun fail(order: Order): Nothing = throw ToolException(\n    \"pay\",\n    \"No order \${order.id}. Ask \" +\n        \"for the id.\",\n)\n")
        assertEquals(emptyList(), check())
    }

    @Test
    fun `a text that reaches a model through a constant or a function of the file needs a line`() {
        write(
            tool,
            "private const val BUSY = \"The desk is busy.\"\nprivate const val LOG = \"Never told to anyone.\"\n" +
                "private fun why(n: Int): String =\n    if (n > 1) \"Too many orders.\" else \"No order given.\"\n" +
                "fun fail(n: Int): Nothing = throw ToolException(\"pay\", \"\$BUSY \${why(n)}\")\n",
        )
        update()
        assertEquals(listOf("demo/Tool.BUSY", "demo/Tool.why", "demo/Tool.why.2"), ids())
    }

    @Test
    fun `the text of a toString needs no line, and the same text in a function of its own does`() {
        places = listOf(ToldPlace(ToldReader.Model, tool))
        fun source(name: String) = write(tool, "fun fail() = Deny(\"No order given.\")\n\nclass Left(val n: Int) {\n    $name() = \"Not searched: \$n links.\"\n}\n")
        source("override fun toString")
        update()
        assertEquals(listOf("demo/Tool.fail"), ids())
        source("fun reasons")
        assertContains(check().first(), "a text for the model has no line, demo/Tool.reasons: \"Not searched: {} links.\"")
    }

    @Test
    fun `a developer's exception needs a line only at a place that says a model reads it`() {
        write(tool, "fun broken(): Exception =\n    KaitConfigurationException(\"E1\", \"Pass an order id.\")\n")
        assertEquals(emptyList(), check())
        places = listOf(ToldPlace(ToldReader.Model, tool, "broken", inException = true))
        assertContains(check().first(), "demo/Tool.broken")
    }

    @Test
    fun `an update keeps the state of a text that did not change and no other`() {
        fun source(second: String) = write(tool, "fun fail(n: Int) = Deny(if (n > 1) \"Too many orders.\" else \"$second\")\n")
        source("No order given.")
        write(TOLD_SENTENCES, "# Read this first.\n")
        update()
        write(TOLD_SENTENCES, root.resolve(TOLD_SENTENCES).readText().replace(" not measured", " measured"))
        assertEquals(emptyList(), check())

        source("There is no order.")
        update()
        assertEquals("# Read this first.", root.resolve(TOLD_SENTENCES).readLines().first())
        assertEquals(listOf("demo/Tool.fail", "demo/Tool.fail.2"), ids())
        assertTrue(lines()[0].endsWith(" measured") && !lines()[0].endsWith("not measured"), lines()[0])
        assertTrue(lines()[1].endsWith(" not measured"), lines()[1])
    }

    @Test
    fun `the texts of one function of a report are one line, and an exempt one has none`() {
        places = listOf(ToldPlace(ToldReader.Agent, report))
        exempt = listOf(ToldPlace(ToldReader.Agent, report, "name"))
        write(report, "fun finding() {\n    say(\"It ran twice.\")\n    say(\"Send the same key.\")\n}\n\nfun name() = \"not a finding\"\n")
        update()
        assertEquals(listOf("demo/Report.finding"), ids())
        write(report, "fun finding() {\n    say(\"It ran twice.\")\n    say(\"Send one key.\")\n}\n\nfun name() = \"not a finding\"\n")
        assertContains(check().first(), "the text demo/Report.finding changed")
    }

    @Test
    fun `a line whose text is gone, a line that cannot be read and a place without a text are problems`() {
        write(tool, "fun fail() = Deny(\"No order given.\")\n")
        update()
        write(TOLD_SENTENCES, root.resolve(TOLD_SENTENCES).readText() + "demo/Tool.old model $tool 0123456789ab not measured\ndemo/Tool.odd model $tool good\n")
        places = listOf(ToldPlace(ToldReader.Model, tool, "gone"))
        val problems = check().joinToString("\n")
        assertContains(problems, "demo/Tool.old names a text that $tool no longer has")
        assertContains(problems, "cannot read `demo/Tool.odd model $tool good`")
        assertContains(problems, "names a place without a text: $tool, gone.")
    }
}
