package dev.ryvn.kait.correctness

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.system.exitProcess

/** Where the suite manifest lives, from the repository root. */
const val SUITE_MANIFEST: String = "verification/suites.json"

/** What one evidence file must hold, as the suite manifest declares it. */
class SuiteSpec(
    val id: String,
    val evidence: String,
    val properties: List<String>,
    val assumptions: List<String>,
    val findings: List<String>,
    val reachability: List<String>,
    val mutants: List<String>,
    val legacyEvidenceSha256: String?,
)

/** The report, or, when [diagnostics] is not empty, a report that only lists them. */
class ReportOutcome(val markdown: String, val diagnostics: List<String>)

/** Writes the report for the repository at args[0] to args[1]; exits 1 after writing a diagnostic report. */
fun main(args: Array<String>) {
    require(args.size == 2) { "usage: CorrectnessReport <repository root> <output file>" }
    exitProcess(writeReport(Path.of(args[0]), Path.of(args[1])))
}

/** Generates the report for [root], writes it to [output] in one move and returns 0, or 1 when it has diagnostics. */
fun writeReport(root: Path, output: Path): Int {
    val outcome = generate(root)
    output.toAbsolutePath().parent?.let { Files.createDirectories(it) }
    val partial = output.resolveSibling(output.name + ".part")
    Files.write(partial, outcome.markdown.toByteArray(Charsets.UTF_8))
    Files.move(partial, output, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    if (outcome.diagnostics.isEmpty()) return 0
    System.err.println("The correctness report found ${outcome.diagnostics.size} problem(s); see $output:")
    outcome.diagnostics.forEach { System.err.println("- $it") }
    return 1
}

/** Reads the suite manifest under [root] and every evidence file it names, and renders the report or its diagnostics. */
fun generate(root: Path): ReportOutcome {
    val diagnostics = mutableListOf<String>()
    val specs = readManifest(root, diagnostics)
    val suites = specs.sortedBy { it.evidence.substringAfterLast('/') }.mapNotNull { spec ->
        readEvidence(root, spec, diagnostics)?.let { spec to it }
    }
    if (specs.isEmpty() && diagnostics.isEmpty()) diagnostics += "$SUITE_MANIFEST names no suite."
    suites.forEach { (spec, evidence) -> validate(root, spec, evidence, diagnostics) }
    if (diagnostics.isNotEmpty()) return ReportOutcome(renderDiagnostics(diagnostics), diagnostics.toList())
    return ReportOutcome(render(root, suites), emptyList())
}

private fun readManifest(root: Path, diagnostics: MutableList<String>): List<SuiteSpec> {
    val file = root.resolve(SUITE_MANIFEST)
    val json = parse(file, SUITE_MANIFEST, diagnostics) as? JsonObject ?: return emptyList()
    val suites = json["suites"] as? JsonArray ?: run {
        diagnostics += "$SUITE_MANIFEST has no \"suites\" array."
        return emptyList()
    }
    return suites.mapIndexedNotNull { index, element ->
        val suite = element as? JsonObject
        val id = suite?.string("id")
        val evidence = suite?.string("evidence")
        if (suite == null || id == null || evidence == null) {
            diagnostics += "$SUITE_MANIFEST: suite ${index + 1} needs a string \"id\" and \"evidence\"."
            return@mapIndexedNotNull null
        }
        fun ids(key: String): List<String> {
            val list = suite[key] as? JsonArray
            val values = list?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            if (list == null || values == null || values.size != list.size) {
                diagnostics += "$SUITE_MANIFEST: suite $id needs \"$key\" as an array of strings."
                return emptyList()
            }
            return values
        }
        SuiteSpec(
            id, evidence, ids("properties"), ids("assumptions"), ids("findings"), ids("reachability"), ids("mutants"),
            suite.string("legacy_evidence_sha256"),
        )
    }.also { specs ->
        specs.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys.forEach {
            diagnostics += "$SUITE_MANIFEST names suite $it more than once."
        }
    }
}

private fun readEvidence(root: Path, spec: SuiteSpec, diagnostics: MutableList<String>): JsonObject? {
    val json = parse(root.resolve(spec.evidence), spec.evidence, diagnostics) ?: return null
    return json as? JsonObject ?: run {
        diagnostics += "${spec.id}: ${spec.evidence} is not a JSON object."
        null
    }
}

private fun parse(file: Path, name: String, diagnostics: MutableList<String>): JsonElement? {
    if (!file.isRegularFile()) {
        diagnostics += "$name is missing."
        return null
    }
    return try {
        Json.parseToJsonElement(String(Files.readAllBytes(file), Charsets.UTF_8))
    } catch (e: IllegalArgumentException) {
        diagnostics += "$name is not valid JSON: ${e.message?.lineSequence()?.firstOrNull()}"
        null
    }
}

private fun validate(root: Path, spec: SuiteSpec, evidence: JsonObject, diagnostics: MutableList<String>) {
    val at = "${spec.id} (${spec.evidence})"
    fun problem(text: String) {
        diagnostics += "$at: $text"
    }
    listOf("subject", "evidence_label", "implementation_conformance", "date", "overall").forEach { key ->
        if (evidence.string(key) == null) problem("\"$key\" is missing or not a string.")
    }
    if (evidence.string("overall") != null && evidence.string("overall") != "PASS") {
        problem("overall is ${evidence.string("overall")}, not PASS.")
    }
    val model = evidence["model"] as? JsonObject
    when {
        model == null -> problem("\"model\" is missing.")
        model.string("commit").let { it == null || it == "uncommitted" } -> problem("the model was not committed when it was checked.")
        (model["modified_since_commit"] as? JsonPrimitive)?.booleanOrNull != false ->
            problem("the model was modified since its commit when it was checked, so the result is not tied to a commit.")
    }
    val tool = evidence["tool"] as? JsonObject
    if (tool == null || listOf("name", "version", "release", "sha256").any { tool.string(it) == null }) {
        problem("\"tool\" needs name, version, release and sha256.")
    }
    listOf("base_run", "large_run").forEach { key ->
        val run = evidence[key] as? JsonObject
        if (run == null) {
            problem("\"$key\" is missing.")
            return@forEach
        }
        if (run.string("result") != "PASS") problem("$key result is ${run.string("result")}, not PASS.")
        listOf("distinct_states", "states_generated", "depth", "wall_seconds").forEach { count ->
            if (run.count(count) == null) problem("$key has no $count count.")
        }
        if (run["bounds"] !is JsonObject) problem("$key has no bounds.")
    }
    checkIds(at, "property", evidence, "properties", "id", spec.properties, diagnostics) { item ->
        if (item.string("result") != "no violation within the bounds") "result is ${item.string("result")}" else null
    }
    checkIds(at, "assumption", evidence, "assumptions", "id", spec.assumptions, diagnostics) { null }
    checkIds(at, "finding", evidence, "findings", "id", spec.findings, diagnostics) { item ->
        if (item.string("result")?.startsWith("reproduced") != true) "is not reproduced (${item.string("result")})"
        else if (item.count("trace_states").let { it == null || it < 1 }) "has no counterexample trace"
        else null
    }
    checkIds(at, "witness", evidence, "reachability", "target", spec.reachability, diagnostics) { item ->
        if (item.string("result") != "reached") "is not reached (${item.string("result")})"
        else if (item.count("trace_states").let { it == null || it < 1 }) "has no witness trace"
        else null
    }
    checkIds(at, "mutant", evidence, "mutants", "id", spec.mutants, diagnostics) { item ->
        val control = item["control"] as? JsonObject
        when {
            item.string("result") != "caught" -> "was missed by ${item.string("target")} (${item.string("result")})"
            item.string("target") == null -> "names no target"
            control != null && control.string("result") != "PASS" -> "control run is ${control.string("result")}, not PASS"
            else -> null
        }
    }
    val missed = (evidence["mutants_missed"] as? JsonArray)
    if (missed == null) problem("\"mutants_missed\" is missing.")
    else if (missed.isNotEmpty()) problem("mutants_missed lists ${missed.joinToString { (it as? JsonPrimitive)?.content ?: it.toString() }}.")
    val caught = evidence.count("mutants_caught")
    if (caught != null && caught != spec.mutants.size.toLong()) {
        problem("mutants_caught is $caught, but the manifest declares ${spec.mutants.size} mutants.")
    }
    checkProvenance(root, spec, evidence, ::problem)
}

private fun checkIds(
    at: String,
    kind: String,
    evidence: JsonObject,
    key: String,
    idKey: String,
    expected: List<String>,
    diagnostics: MutableList<String>,
    itemProblem: (JsonObject) -> String?,
) {
    val list = evidence[key] as? JsonArray ?: run {
        diagnostics += "$at: \"$key\" is missing."
        return
    }
    val items = list.mapNotNull { it as? JsonObject }
    if (items.size != list.size) diagnostics += "$at: \"$key\" holds an entry that is not an object."
    val ids = items.map { it.string(idKey) }
    if (ids.any { it == null }) diagnostics += "$at: a $kind in \"$key\" has no \"$idKey\"."
    val named = ids.filterNotNull()
    named.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.sortedWith(naturalOrder).forEach {
        diagnostics += "$at: $kind $it is listed more than once."
    }
    (expected.toSet() - named.toSet()).sortedWith(naturalOrder).forEach {
        diagnostics += "$at: $kind $it, declared in $SUITE_MANIFEST, is missing from the evidence."
    }
    (named.toSet() - expected.toSet()).sortedWith(naturalOrder).forEach {
        diagnostics += "$at: $kind $it is in the evidence but not declared in $SUITE_MANIFEST."
    }
    items.filter { it.string(idKey) in expected }.sortedWith(compareBy(naturalOrder) { it.string(idKey)!! }).forEach { item ->
        itemProblem(item)?.let { diagnostics += "$at: $kind ${item.string(idKey)} $it." }
    }
}

private fun checkProvenance(root: Path, spec: SuiteSpec, evidence: JsonObject, problem: (String) -> Unit) {
    val inputs = evidence["inputs"]
    if (inputs == null || inputs is JsonNull) {
        val digest = sha256(root.resolve(spec.evidence))
        if (spec.legacyEvidenceSha256 == null || digest != spec.legacyEvidenceSha256) {
            problem(
                "has no input digests, and its SHA-256 $digest is not the legacy digest $SUITE_MANIFEST allows " +
                    "(${spec.legacyEvidenceSha256 ?: "none"}); run verification/run.sh again to record them.",
            )
        }
        return
    }
    val listed = (inputs as? JsonArray)?.mapNotNull { it as? JsonObject } ?: run {
        problem("\"inputs\" is not an array of objects.")
        return
    }
    val recorded = listed.mapNotNull { item -> item.string("path")?.let { it to item.string("sha256") } }
    if (recorded.size != listed.size) problem("an input has no path.")
    val current = modelInputs(root, evidence)
    (current - recorded.map { it.first }.toSet()).sortedWith(naturalOrder).forEach {
        problem("model input $it has no recorded digest: the evidence is older than the model.")
    }
    recorded.sortedWith(compareBy(naturalOrder) { it.first }).forEach { (path, digest) ->
        val file = root.resolve(path)
        when {
            !file.isRegularFile() -> problem("model input $path no longer exists.")
            sha256(file) != digest -> problem("model input $path changed after the run (SHA-256 ${sha256(file)}, recorded $digest).")
        }
    }
}

/** The model files the evidence names, directories expanded to their `.tla` files, by path from the root. */
private fun modelInputs(root: Path, evidence: JsonObject): Set<String> {
    val files = ((evidence["model"] as? JsonObject)?.get("files") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.content }
    return files.flatMap { path ->
        val file = root.resolve(path)
        if (path.endsWith("/") && file.isDirectory()) {
            file.listDirectoryEntries("*.tla").map { path + it.name }
        } else {
            listOf(path)
        }
    }.toSet()
}

private fun renderDiagnostics(diagnostics: List<String>): String = buildString {
    append("# Correctness report: not produced\n\n")
    append("The evidence under verification/evidence did not pass the checks of the correctness report, so no ")
    append("result is reported and no count is shown. Fix each problem and run the task again; model results come ")
    append("only from verification/run.sh.\n\n")
    diagnostics.forEach { append("- ").append(escape(it)).append('\n') }
}

private fun render(root: Path, suites: List<Pair<SuiteSpec, JsonObject>>): String = buildString {
    append("# Correctness report\n\n")
    append("Model-checking evidence for Kait's designs, read from ").append(code(SUITE_MANIFEST))
    append(" and the evidence files it names. Each result was found by TLC within the bounds stated with it, ")
    append("against a model of the design. It is not a proof, and it is not a test of the Kotlin implementation, ")
    append("which its own tests check separately; this report counts no implementation test.\n")
    suites.forEach { (spec, evidence) -> renderSuite(root, spec, evidence) }
}

private fun StringBuilder.renderSuite(root: Path, spec: SuiteSpec, evidence: JsonObject) {
    val model = evidence["model"] as JsonObject
    val tool = evidence["tool"] as JsonObject
    val base = evidence["base_run"] as JsonObject
    val large = evidence["large_run"] as JsonObject
    append("\n## ").append(escape(evidence.string("subject")!!)).append("\n\n")
    append("**Checked within stated bounds.** No violation was found at the base and the large bounds below; ")
    append("every witness was reached")
    if (spec.findings.isNotEmpty()) append(", every finding reproduced")
    append(" and every mutant caught by its target.\n\n")
    append("- Suite: ").append(code(spec.id)).append(", evidence ").append(code(spec.evidence)).append('\n')
    append("- Label: ").append(escape(evidence.string("evidence_label")!!)).append('\n')
    append("- Model: commit ").append(code(model.string("commit")!!)).append(", not modified since that commit; files ")
    append(((model["files"] as? JsonArray).orEmpty()).mapNotNull { (it as? JsonPrimitive)?.content }.sortedWith(naturalOrder).joinToString(", ") { code(it) })
    append('\n')
    val inputs = evidence["inputs"] as? JsonArray
    if (inputs != null) {
        append("- Provenance: the SHA-256 of all ").append(inputs.size).append(" model inputs matches the files in the repository\n")
    } else {
        append("- Provenance: unverified. This evidence was written before run.sh recorded input digests; it is accepted ")
        append("only at its committed SHA-256 ").append(code(spec.legacyEvidenceSha256!!)).append(" until it is regenerated\n")
    }
    append("- Tool: ").append(escape(tool.string("name")!!)).append(' ').append(escape(tool.string("version")!!))
    append(", release ").append(escape(tool.string("release")!!)).append(", jar SHA-256 ").append(code(tool.string("sha256")!!))
    tool.string("image")?.let { append(", image ").append(code(it)) }
    tool.count("workers")?.let { append(", ").append(it).append(" workers") }
    append('\n')
    append("- Date of the base run: ").append(escape(evidence.string("date")!!)).append('\n')
    append("- Implementation conformance: ").append(escape(evidence.string("implementation_conformance")!!)).append('\n')
    append("- Overall: ").append(escape(evidence.string("overall")!!)).append('\n')

    append("\n### Runs\n\n")
    append("| Run | Configuration | Result | Distinct states | States generated | Depth | TLC time | Wall seconds | Heap | Checks |\n")
    append("|---|---|---|---:|---:|---:|---|---:|---|---|\n")
    listOf("base" to base, "large" to large).forEach { (label, run) ->
        append("| ").append(label).append(" | ").append(code(run.string("config") ?: "")).append(" | ").append(cell(run.string("result")))
        append(" | ").append(run.count("distinct_states")).append(" | ").append(run.count("states_generated"))
        append(" | ").append(run.count("depth")).append(" | ").append(cell(run.string("tlc_time")))
        append(" | ").append(run.count("wall_seconds")).append(" | ").append(cell(run.string("heap")))
        append(" | ").append(cell(run.string("checks"))).append(" |\n")
    }

    append("\n### Bounds\n\n")
    val baseBounds = base["bounds"] as JsonObject
    val largeBounds = large["bounds"] as JsonObject
    append("| Bound | Base | Large |\n|---|---|---|\n")
    (baseBounds.keys + largeBounds.keys).toSortedSet(naturalOrder).forEach { key ->
        append("| ").append(cell(key)).append(" | ").append(cell(baseBounds.string(key) ?: baseBounds[key]?.toString()))
        append(" | ").append(cell(largeBounds.string(key) ?: largeBounds[key]?.toString())).append(" |\n")
    }
    evidence.string("bounds_note")?.let { append("\nNote: ").append(escape(it)).append(".\n") }

    append("\n### Assumptions\n\n")
    val assumptions = items(evidence, "assumptions", "id")
    if (assumptions.isEmpty()) {
        append("None stated as constants of the model; its idealisations are listed at the top of the model file.\n")
    } else {
        append("| Id | Constant | Assumption | Value in the base and large runs | Dropped in findings |\n|---|---|---|---|---|\n")
        assumptions.forEach { item ->
            append("| ").append(cell(item.string("id"))).append(" | ").append(code(item.string("constant") ?: "")).append(" | ")
            append(cell(item.string("claim"))).append(" | ").append(cell(item.string("value_in_base_and_large_runs"))).append(" | ")
            append(cell(strings(item["dropped_in_findings"]).sortedWith(naturalOrder).joinToString(", "))).append(" |\n")
        }
    }

    append("\n### Properties\n\n")
    append("| Id | Name | Claim | Result | Mutants caught |\n|---|---|---|---|---|\n")
    items(evidence, "properties", "id").forEach { item ->
        append("| ").append(cell(item.string("id"))).append(" | ").append(code(item.string("name") ?: "")).append(" | ")
        append(cell(item.string("claim"))).append(" | ").append(cell(item.string("result"))).append(" | ")
        append(cell(strings(item["mutants_caught"]).sortedWith(naturalOrder).joinToString(", "))).append(" |\n")
    }

    append("\n### Reachability\n\n")
    append("| Witness | Result | Trace states |\n|---|---|---:|\n")
    items(evidence, "reachability", "target").forEach { item ->
        append("| ").append(cell(item.string("target"))).append(" | ").append(cell(item.string("result"))).append(" | ")
        append(item.count("trace_states")).append(" |\n")
    }

    append("\n### Findings and dropped assumptions\n\n")
    val findings = items(evidence, "findings", "id")
    if (findings.isEmpty()) {
        append("None: this model states no assumption as a constant to drop.\n")
    } else {
        append("| Id | Finding | Assumption dropped | Property | Result | Trace states |\n|---|---|---|---|---|---:|\n")
        findings.forEach { item ->
            append("| ").append(cell(item.string("id"))).append(" | ").append(cell(item.string("finding"))).append(" | ")
            append(code(item.string("override") ?: "")).append(" | ").append(code(item.string("property") ?: "")).append(" | ")
            append(cell(item.string("result"))).append(" | ").append(item.count("trace_states")).append(" |\n")
        }
    }

    append("\n### Mutants\n\n")
    val mutants = items(evidence, "mutants", "id")
    append(mutants.count { it.string("result") == "caught" }).append(" of ").append(mutants.size)
    append(" mutants caught by their target; none missed.\n\n")
    append("| Id | Defect | Target | Result | Trace states | Distinct states | Control run |\n|---|---|---|---|---:|---:|---|\n")
    mutants.forEach { item ->
        val control = item["control"] as? JsonObject
        append("| ").append(cell(item.string("id"))).append(" | ").append(cell(item.string("defect"))).append(" | ")
        append(code(item.string("target") ?: "")).append(" | ").append(cell(item.string("result"))).append(" | ")
        append(item.count("trace_states")).append(" | ").append(item.count("distinct_states")).append(" | ")
        if (control == null) {
            append("none")
        } else {
            append(code(control.string("checks") ?: "")).append(' ').append(cell(control.string("result")))
            control.count("distinct_states")?.let { append(", ").append(it).append(" distinct states") }
        }
        append(" |\n")
    }
}

private fun items(evidence: JsonObject, key: String, idKey: String): List<JsonObject> =
    (evidence[key] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        .sortedWith(compareBy(naturalOrder) { it.string(idKey) ?: "" })

private fun strings(element: JsonElement?): List<String> =
    (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.count(key: String): Long? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }

private fun sha256(file: Path): String? =
    if (!file.exists()) null
    else MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)).joinToString("") { "%02x".format(it) }

/** Orders ids such as P2 before P10 and M03a before M03b: digit runs compare as numbers. */
val naturalOrder: Comparator<String> = Comparator { a, b ->
    val left = chunks(a)
    val right = chunks(b)
    for (i in 0 until minOf(left.size, right.size)) {
        val x = left[i]
        val y = right[i]
        val compared = if (x.first() .isDigit() && y.first().isDigit()) {
            compareValuesBy(x, y, { it.trimStart('0').length }, { it.trimStart('0') })
        } else {
            x.compareTo(y)
        }
        if (compared != 0) return@Comparator compared
    }
    compareValues(left.size, right.size).takeIf { it != 0 } ?: a.compareTo(b)
}

private fun chunks(text: String): List<String> = Regex("\\d+|\\D+").findAll(text).map { it.value }.toList().ifEmpty { listOf("") }

/** Text from an evidence file as Markdown that shows it literally and holds no HTML. */
fun escape(text: String): String = buildString {
    text.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').forEach { c ->
        when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '\\', '`', '*', '_', '[', ']', '|', '#', '!', '{', '}', '(', ')' -> append('\\').append(c)
            else -> append(c)
        }
    }
}

private fun cell(text: String?): String = escape(text ?: "")

private fun code(text: String): String = "`" + text.replace("`", "'").replace("|", "\\|").replace('\n', ' ') + "`"
