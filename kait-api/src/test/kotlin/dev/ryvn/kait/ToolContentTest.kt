@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@Serializable
private data class Search(val query: String, val offset: Int = 0)

@Serializable
private data class Origin(val document: String, val page: Int)

/** What a tool gives beside its text, and who gets which of it. */
class ToolContentTest {
    private val query = buildJsonObject { put("query", "rent") }
    private val rent = ToolContent("The rent is 1200.")
        .withParts(listOf(UnknownContentPart("image", buildJsonObject { put("url", "https://example.com/a.png") })))
        .withArtifact("sources", listOf(Origin("lease", 3)))
        .withNext("search", Search("rent", offset = 20))

    private fun managed(block: ToolsBuilder<String>.() -> Unit): ManagedTool<String> =
        ToolsBuilder<String>().apply(block).buildManaged().single()

    @Test
    fun `the content types keep value semantics and each with function changes one field`() {
        val base = ToolContent("text").withArtifact("a", 1).withNext(NextToolCall("search", query))
        assertValueContract(
            base,
            same = ToolContent("text").withArtifact("a", 1).withNext(NextToolCall("search", query)),
            variants = mapOf(
                "text" to base.withText("other"),
                "parts" to base.withParts(listOf(TextContentPart("more"))),
                "artifacts" to base.withArtifacts(emptyList()),
                "next" to base.withNext(null),
            ),
        )
        val artifact = ToolArtifact("sources", JsonPrimitive(1))
        assertValueContract(
            artifact,
            same = ToolArtifact("sources", JsonPrimitive(1)),
            variants = mapOf("name" to artifact.withName("rows"), "value" to artifact.withValue(JsonPrimitive(2))),
        )
        val next = NextToolCall("search", query)
        assertValueContract(
            next,
            same = NextToolCall("search", JsonObject(query)),
            variants = mapOf("toolName" to next.withToolName("read"), "arguments" to next.withArguments(JsonObject(emptyMap()))),
        )
    }

    @Test
    fun `an artifact is read back as the type it was made from, and a name nobody used is null`() {
        assertEquals(listOf(Origin("lease", 3)), rent.artifact<List<Origin>>("sources"))
        assertNull(rent.artifact<List<Origin>>("rows"))
        val wider = ToolContent("").withArtifact("origin", buildJsonObject { put("document", "lease"); put("page", 3); put("added", true) })
        assertEquals(Origin("lease", 3), wider.artifact<Origin>("origin"))
        val price = buildJsonObject { put("price", kotlinx.serialization.json.JsonUnquotedLiteral("19.90")) }
        assertEquals("""{"price":19.90}""", ToolContent("").withArtifact("price", price).artifacts.single().value.toString())
    }

    @Test
    fun `the next call takes the tool's input class, and an input that is no object is refused`() {
        assertEquals(NextToolCall("search", buildJsonObject { put("query", "rent"); put("offset", 20) }), rent.next)
        val error = assertFailsWith<IllegalArgumentException> { ToolContent("").withNext("search", 20) }
        assertContains(error.message!!, "'search' does not encode as a JSON object")
    }

    @Test
    fun `a read tool that returns content gives its text to call and all of it to callForContent`() = runTest {
        val shapes = listOf(
            managed { readTool<Search, ToolContent>("search", "Search") { _ -> rent } },
            managed { readTool<Search, ToolContent>("search", "Search", timeout = null) { _ -> rent } },
            managed { readTool<Search, ToolContent>("search", "Search", allow = { _, _ -> ToolDecision.Allow }) { _, _ -> rent } },
        )
        for (tool in shapes) {
            assertEquals("The rent is 1200.", tool.call(query, "ctx"))
            assertEquals(rent, tool.callForContent(query, "ctx"))
        }
    }

    @Test
    fun `a write tool returns content, a string or a value by the type that is named`() = runTest {
        val allow: suspend (Search, String) -> ToolDecision = { _, _ -> ToolDecision.Allow }
        val content = managed {
            writeTool<Search, ToolContent>("save", "Save", allow, idempotencyKey = { input, _ -> input.query }) { _, _, key ->
                rent.withText("saved $key")
            }
        }
        assertEquals("saved rent", content.call(query, "ctx"))
        assertEquals(rent.withText("saved rent"), content.callForContent(query, "ctx"))
        val value = managed {
            writeTool<Search, Origin>("save", "Save", allow, repeat = WriteRepeat.NewWrite) { input, _, _ -> Origin(input.query, 1) }
        }
        assertEquals(ToolContent("""{"document":"rent","page":1}"""), value.callForContent(query, "ctx"))
        val text = managed { writeTool<Search>("save", "Save", allow, idempotencyKey = { input, _ -> input.query }) { _, _, _ -> "saved" } }
        assertEquals(ToolContent("saved"), text.callForContent(query, "ctx"))
    }

    @Test
    fun `an admission runs once, whichever of its two functions is called`() = runTest {
        val tool = ToolsBuilder<String>().apply { readTool<Search, ToolContent>("search", "Search") { _ -> rent } }.build().single()
        val admitted = tool.admit(query, "ctx") as ToolAdmission.Admitted

        assertEquals(rent, admitted.executeForContent("key"))
        assertEquals("KAIT-E134", assertFailsWith<KaitConfigurationException> { admitted.execute("key") }.code)
    }

    @Test
    fun `a middleware that replaces the text keeps the rest of the content`() {
        val result = ToolResult("c1", "").withContent(rent)

        assertEquals("The rent is 1200.", result.text)
        assertEquals(rent.withText("cut"), result.withText("cut").content)
        assertEquals(rent, result.withIsError(true).withOutcome(ToolCallOutcome.Unknown).withToolCallId("c2").content)
        assertEquals(ToolContent("plain"), ToolResult("c1", "plain").content)
    }

    @Test
    fun `an unmanaged port gives the whole content with the result`() = runTest {
        val tools = ToolsBuilder<String>().apply { readTool<Search, ToolContent>("search", "Search") { _ -> rent } }.build()

        val result = tools.asUnmanagedPort("ctx", "run-1").call(ToolCall("c1", "search", query), step = 0, index = 0)

        assertEquals(rent, result.content)
        assertEquals("c1", result.toolCallId)
    }
}
