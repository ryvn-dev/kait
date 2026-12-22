package dev.ryvn.kait.correctness

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReportFixturesTest {
    private val root: Path = Files.createTempDirectory("correctness-report")

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun write(path: String, text: String) {
        val file = root.resolve(path)
        file.parent.createDirectories()
        file.writeText(text)
    }

    private fun manifest(legacy: String? = null) = write(
        SUITE_MANIFEST,
        buildJsonObject {
            putJsonArray("suites") {
                add(
                    buildJsonObject {
                        put("id", "demo")
                        put("evidence", "verification/evidence/demo.json")
                        if (legacy != null) put("legacy_evidence_sha256", legacy)
                        putJsonArray("properties") { add(JsonPrimitive("D2")); add(JsonPrimitive("D10")); add(JsonPrimitive("D1")) }
                        putJsonArray("assumptions") { add(JsonPrimitive("A1")) }
                        putJsonArray("findings") { add(JsonPrimitive("F1")) }
                        putJsonArray("reachability") { add(JsonPrimitive("Started")); add(JsonPrimitive("Replay")) }
                        putJsonArray("mutants") { add(JsonPrimitive("DM1")); add(JsonPrimitive("DM2")) }
                    },
                )
            }
        }.toString(),
    )

    private fun models() {
        write("verification/tla/Demo.tla", "---- MODULE Demo ----\n====\n")
        write("verification/tla/Demo.cfg", "CONSTANTS\n    TTL = 2\n")
        write("verification/tla/demo-mutants/DM1_A.tla", "---- MODULE DM1_A ----\n====\n")
        write("verification/tla/demo-mutants/DM2_B.tla", "---- MODULE DM2_B ----\n====\n")
    }

    private fun inputs(): JsonArray = buildJsonArray {
        listOf(
            "verification/tla/Demo.cfg",
            "verification/tla/Demo.tla",
            "verification/tla/demo-mutants/DM1_A.tla",
            "verification/tla/demo-mutants/DM2_B.tla",
        ).forEach { path ->
            add(buildJsonObject { put("path", path); put("sha256", sha256(root.resolve(path).readText())) })
        }
    }

    private fun run(config: String) = buildJsonObject {
        put("config", config)
        putJsonObject("bounds") { put("TTL", "2"); put("Workers", "{w1, w2}") }
        put("result", "PASS")
        put("distinct_states", 53437)
        put("states_generated", 185431)
        put("depth", 17)
        put("tlc_time", "01s")
        put("wall_seconds", 3)
        put("heap", "default")
        put("checks", "TypeOK, D1 to D10")
    }

    private fun evidence(withInputs: Boolean = true, edit: (MutableMap<String, JsonElement>) -> Unit = {}): JsonObject {
        val map = buildJsonObject {
            put("subject", "Demo suite <b>with</b> a | pipe")
            put("evidence_label", "Model-checked within the stated bounds")
            put("implementation_conformance", "none yet")
            put("date", "2026-12-22T00:00:00Z")
            putJsonObject("model") {
                putJsonArray("files") {
                    add(JsonPrimitive("verification/tla/Demo.tla"))
                    add(JsonPrimitive("verification/tla/Demo.cfg"))
                    add(JsonPrimitive("verification/tla/demo-mutants/"))
                }
                put("commit", "0123456789abcdef0123456789abcdef01234567")
                put("modified_since_commit", false)
            }
            if (withInputs) put("inputs", inputs())
            putJsonObject("tool") {
                put("name", "TLC"); put("version", "2.19"); put("release", "v1.8.0"); put("sha256", "abc"); put("workers", 6)
            }
            put("base_run", run("verification/tla/Demo.cfg"))
            put("large_run", run("verification/tla/DemoLarge.cfg"))
            putJsonArray("assumptions") {
                add(buildJsonObject { put("id", "A1"); put("constant", "Assumed"); put("claim", "it holds"); put("value_in_base_and_large_runs", "TRUE"); putJsonArray("dropped_in_findings") { add(JsonPrimitive("F1")) } })
            }
            putJsonArray("properties") {
                listOf("D1", "D10", "D2").forEach { id ->
                    add(buildJsonObject { put("id", id); put("name", "${id}_Name"); put("claim", "claim of $id"); put("result", "no violation within the bounds"); putJsonArray("mutants_caught") {} })
                }
            }
            putJsonArray("reachability") {
                listOf("Started", "Replay").forEach { add(buildJsonObject { put("target", it); put("result", "reached"); put("trace_states", 4) }) }
            }
            putJsonArray("findings") {
                add(buildJsonObject { put("id", "F1"); put("module", "F1_Drop"); put("finding", "needs A1"); put("override", "Assumed = FALSE"); put("property", "D1_Name"); put("result", "reproduced: the property is violated without the assumption"); put("trace_states", 5) })
            }
            putJsonArray("mutants") {
                listOf("DM2", "DM1").forEach { id ->
                    add(buildJsonObject { put("id", id); put("module", "${id}_X"); put("defect", "defect $id"); put("target", "D1_Name"); put("result", "caught"); put("trace_states", 3); put("distinct_states", 10); put("control", kotlinx.serialization.json.JsonNull) })
                }
            }
            put("mutants_caught", 2)
            putJsonArray("mutants_missed") {}
            put("overall", "PASS")
        }.toMutableMap()
        edit(map)
        return JsonObject(map)
    }

    private fun evidenceFile(json: JsonObject) = write("verification/evidence/demo.json", json.toString())

    private fun valid() {
        manifest()
        models()
        evidenceFile(evidence())
    }

    private fun JsonObject.reversedArrays(): JsonObject = JsonObject(
        entries.reversed().associate { (key, value) ->
            key to when (value) {
                is JsonArray -> JsonArray(value.reversed().map { if (it is JsonObject) it.reversedArrays() else it })
                is JsonObject -> value.reversedArrays()
                else -> value
            }
        },
    )

    @Test
    fun `a valid suite gets the bounded headline and every id in natural order`() {
        valid()
        val outcome = generate(root)
        assertEquals(emptyList(), outcome.diagnostics)
        val report = outcome.markdown
        assertTrue("**Checked within stated bounds.**" in report)
        assertFalse(Regex("\\b(proven|verified)\\b", RegexOption.IGNORE_CASE).containsMatchIn(report))
        assertTrue(report.indexOf("| D1 |") < report.indexOf("| D2 |") && report.indexOf("| D2 |") < report.indexOf("| D10 |"))
        assertTrue("| A1 | `Assumed` | it holds | TRUE | F1 |" in report)
        assertTrue("2 of 2 mutants caught" in report)
        assertTrue("the SHA-256 of all 4 model inputs matches" in report)
    }

    @Test
    fun `the report is the same bytes whatever order the evidence lists things in`() {
        valid()
        val first = generate(root).markdown
        evidenceFile(evidence().reversedArrays())
        val second = generate(root).markdown
        assertEquals(first, second)
        assertFalse('\r' in first)
        assertFalse(Regex("\\d{2}:\\d{2}:\\d{2}").containsMatchIn(first.replace("2026-12-22T00:00:00Z", "")))
    }

    @Test
    fun `evidence text is escaped so it shows literally and holds no HTML`() {
        valid()
        val report = generate(root).markdown
        assertTrue("Demo suite &lt;b&gt;with&lt;/b&gt; a \\| pipe" in report)
        assertFalse("<b>" in report)
    }

    @Test
    fun `a removed id fails the report and names it`() {
        manifest()
        models()
        evidenceFile(
            evidence {
                it["properties"] = JsonArray((it["properties"] as JsonArray).filter { p -> (p as JsonObject)["id"] != JsonPrimitive("D10") })
            },
        )
        val outcome = generate(root)
        assertTrue(outcome.diagnostics.any { "property D10, declared in $SUITE_MANIFEST, is missing from the evidence" in it }, outcome.diagnostics.toString())
        assertTrue(outcome.markdown.startsWith("# Correctness report: not produced"))
        assertFalse("Checked within stated bounds" in outcome.markdown)
        assertFalse("53437" in outcome.markdown)
    }

    @Test
    fun `an id the manifest does not declare fails the report`() {
        manifest()
        models()
        evidenceFile(
            evidence {
                it["reachability"] = JsonArray(
                    (it["reachability"] as JsonArray) + buildJsonObject { put("target", "Extra"); put("result", "reached"); put("trace_states", 2) },
                )
            },
        )
        assertTrue(generate(root).diagnostics.any { "witness Extra is in the evidence but not declared" in it })
    }

    @Test
    fun `a model input changed after the run fails the report`() {
        valid()
        write("verification/tla/demo-mutants/DM2_B.tla", "---- MODULE DM2_B ----\nEdited == TRUE\n====\n")
        val outcome = generate(root)
        assertTrue(outcome.diagnostics.any { "model input verification/tla/demo-mutants/DM2_B.tla changed after the run" in it }, outcome.diagnostics.toString())
        assertFalse("Checked within stated bounds" in outcome.markdown)
    }

    @Test
    fun `a model input added after the run fails the report`() {
        valid()
        write("verification/tla/demo-mutants/DM3_C.tla", "---- MODULE DM3_C ----\n====\n")
        assertTrue(generate(root).diagnostics.any { "model input verification/tla/demo-mutants/DM3_C.tla has no recorded digest" in it })
    }

    @Test
    fun `a missed mutant fails the report`() {
        manifest()
        models()
        evidenceFile(
            evidence {
                it["mutants"] = JsonArray(
                    (it["mutants"] as JsonArray).map { m ->
                        val o = m as JsonObject
                        if (o["id"] == JsonPrimitive("DM2")) JsonObject(o + ("result" to JsonPrimitive("missed"))) else o
                    },
                )
                it["mutants_caught"] = JsonPrimitive(1)
                it["mutants_missed"] = buildJsonArray { add(JsonPrimitive("DM2")) }
                it["overall"] = JsonPrimitive("FAIL")
            },
        )
        val diagnostics = generate(root).diagnostics
        assertTrue(diagnostics.any { "mutant DM2 was missed by D1_Name" in it }, diagnostics.toString())
        assertTrue(diagnostics.any { "overall is FAIL" in it })
    }

    @Test
    fun `a failed large run or an unreached witness fails the report`() {
        manifest()
        models()
        evidenceFile(
            evidence {
                it["large_run"] = JsonObject((it["large_run"] as JsonObject) + ("result" to JsonPrimitive("VIOLATED D1_Name")))
                it["reachability"] = JsonArray(
                    (it["reachability"] as JsonArray).map { r ->
                        val o = r as JsonObject
                        if (o["target"] == JsonPrimitive("Replay")) JsonObject(o + ("result" to JsonPrimitive("not reached"))) else o
                    },
                )
            },
        )
        val diagnostics = generate(root).diagnostics
        assertTrue(diagnostics.any { "large_run result is VIOLATED D1_Name" in it }, diagnostics.toString())
        assertTrue(diagnostics.any { "witness Replay is not reached" in it }, diagnostics.toString())
    }

    @Test
    fun `a model modified since its commit fails the report`() {
        manifest()
        models()
        evidenceFile(
            evidence {
                it["model"] = JsonObject((it["model"] as JsonObject) + ("modified_since_commit" to JsonPrimitive(true)))
            },
        )
        assertTrue(generate(root).diagnostics.any { "modified since its commit" in it })
    }

    @Test
    fun `evidence without input digests passes only at the legacy digest and says provenance is unverified`() {
        models()
        val legacy = evidence(withInputs = false)
        evidenceFile(legacy)
        manifest(legacy = sha256(legacy.toString()))
        val accepted = generate(root)
        assertEquals(emptyList(), accepted.diagnostics)
        assertTrue("Provenance: unverified" in accepted.markdown)

        manifest(legacy = sha256("something else"))
        val refused = generate(root)
        assertTrue(refused.diagnostics.any { "has no input digests" in it }, refused.diagnostics.toString())
    }

    @Test
    fun `a missing evidence file or manifest fails with a diagnostic, not an exception`() {
        manifest()
        assertTrue(generate(root).diagnostics.any { "verification/evidence/demo.json is missing" in it })
        Files.delete(root.resolve(SUITE_MANIFEST))
        assertTrue(generate(root).diagnostics.any { "$SUITE_MANIFEST is missing" in it })
    }

    @Test
    fun `writeReport writes the diagnostic report and returns 1, or the report and returns 0`() {
        manifest()
        models()
        evidenceFile(evidence { it["overall"] = JsonPrimitive("FAIL") })
        val output = root.resolve("build/reports/correctness.md")
        assertEquals(1, writeReport(root, output))
        assertTrue(output.readText().startsWith("# Correctness report: not produced"))
        evidenceFile(evidence())
        assertEquals(0, writeReport(root, output))
        assertTrue("Checked within stated bounds" in output.readText())
        assertFalse(Files.exists(root.resolve("build/reports/correctness.md.part")))
    }

    @Test
    fun `natural order puts numbers by value and letters after`() {
        assertEquals(
            listOf("M01a", "M01b", "M2", "M03a", "M10", "P2", "P10", "Table"),
            listOf("P10", "Table", "M10", "M03a", "P2", "M01b", "M2", "M01a").sortedWith(naturalOrder),
        )
    }
}
