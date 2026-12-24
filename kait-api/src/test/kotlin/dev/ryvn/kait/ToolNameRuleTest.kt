@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Serializable
private data class NameInput(val value: String)

class ToolNameRuleTest {
    private val schema = buildJsonObject { put("type", "object") }

    private fun registrations(name: String): Map<String, ToolsBuilder<Unit>.() -> Unit> = mapOf(
        "readTool" to { readTool<NameInput>(name, "Read") { "read" } },
        "writeTool" to { writeTool<NameInput>(name, "Write", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "written" } },
        "externalTool" to { externalTool(name, "External", schema, writes = false) { _, _, _ -> "external" } },
        "add" to { add(Tool(name, "Built", schema) { _, _, _ -> ToolContent("built") }) },
    )

    private fun assertRejected(name: String) {
        registrations(name).forEach { (path, register) ->
            val error = assertFailsWith<KaitConfigurationException>("$path accepted '$name'") {
                ToolsBuilder<Unit>().register()
            }
            assertEquals("KAIT-E213", error.code, path)
            assertEquals(RunOutcome.ConfigurationError, error.outcome, path)
            assertTrue(error.message!!.contains("'$name'"), "$path: ${error.message}")
            assertTrue(error.message!!.contains("^[a-zA-Z0-9_-]{1,64}$"), "$path: ${error.message}")
        }
    }

    private fun assertAccepted(name: String) {
        registrations(name).forEach { (path, register) ->
            val tools = ToolsBuilder<Unit>().apply(register).build()
            assertEquals(listOf(name), tools.map { it.name }, path)
        }
    }

    @Test
    fun `names of length 1 and 64 register on every path`() {
        assertAccepted("a")
        assertAccepted("a".repeat(64))
    }

    @Test
    fun `a name of length 65 fails registration on every path`() {
        assertRejected("a".repeat(65))
    }

    @Test
    fun `dot, space, unicode letter and empty names fail registration on every path`() {
        listOf("purchase.create", "book room", "café", "").forEach(::assertRejected)
    }

    @Test
    fun `names valid before the rule stay valid`() {
        listOf("search", "purchase_create", "book-room", "getWeather2", "A_b-9").forEach(::assertAccepted)
    }

    @Test
    fun `a second tool with a registered name fails with KAIT-E216 on every path`() {
        val paths = registrations("lookup")
        for ((first, registerFirst) in paths) {
            for ((second, registerSecond) in paths) {
                val builder = ToolsBuilder<Unit>().apply(registerFirst)
                val error = assertFailsWith<KaitConfigurationException>("$first then $second accepted a duplicate") {
                    builder.registerSecond()
                }
                assertEquals("KAIT-E216", error.code, "$first then $second")
                assertEquals(RunOutcome.ConfigurationError, error.outcome, "$first then $second")
                assertTrue(error.message!!.contains("'lookup'"), "$first then $second: ${error.message}")
                assertTrue(error.message!!.contains("unique name"), "$first then $second: ${error.message}")
                assertEquals(listOf("lookup"), builder.build().map { it.name }, "$first then $second")
            }
        }
    }

    @Test
    fun `a rejected name suggests a portable rename`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Unit>().readTool<NameInput>("purchase.create", "Read") { "read" }
        }
        assertTrue(error.message!!.contains("'purchase_create'"), error.message)
    }
}
