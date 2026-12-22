package dev.ryvn.kait.correctness

import java.io.File

internal const val ARCHITECTURE_PAGE: String = "docs/architecture.md"
private const val MODULE_MANIFEST = "gradle/modules.txt"
private const val GRAPH_START = "<!-- module-graph:start -->"
private const val GRAPH_END = "<!-- module-graph:end -->"
private const val SEQUENCE_HEADING = "One approved write"

/** The library modules of the build, each with the library modules its main code depends on. */
class ModuleGraph(val dependencies: Map<String, List<String>>) {
    companion object {
        /** Reads `module=dependency,dependency;module=`, the form the build passes. */
        fun parse(text: String): ModuleGraph = ModuleGraph(
            text.split(';').filter(String::isNotBlank).associate { entry ->
                entry.substringBefore('=') to entry.substringAfter('=').split(',').filter(String::isNotBlank)
            },
        )
    }
}

/** The Mermaid graph of [graph], sorted; [notes] holds what gradle/modules.txt says about a module that is not stable. */
internal fun renderModuleGraph(graph: ModuleGraph, notes: Map<String, String>): String = buildString {
    fun id(module: String) = module.replace('-', '_')
    appendLine("```mermaid")
    appendLine("flowchart TD")
    for (module in graph.dependencies.keys.sorted()) {
        val note = notes[module]?.let { "<br/>$it" }.orEmpty()
        appendLine("    ${id(module)}[\"$module$note\"]")
    }
    for ((module, dependencies) in graph.dependencies.toSortedMap()) {
        for (dependency in dependencies.sorted()) appendLine("    ${id(module)} --> ${id(dependency)}")
    }
    append("```")
}

/** `experimental`, `unpublished` or both, for each module of gradle/modules.txt that is one of them. */
private fun moduleNotes(root: File): Map<String, String> =
    root.resolve(MODULE_MANIFEST).readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
        .associate { line ->
            val fields = line.split(Regex("""\s+"""))
            fields.first() to fields.drop(1).filter { it == "experimental" || it == "unpublished" }.sorted().joinToString()
        }
        .filterValues(String::isNotEmpty)

/** Fails when the module graph on docs/architecture.md is not the build's, or its sequence names a function that is gone. */
fun checkArchitecture(root: File, graph: ModuleGraph): CheckOutcome {
    val page = readPage(root, ARCHITECTURE_PAGE)
    val problems = mutableListOf<String>()
    when (graphBlock(page)) {
        null -> problems += "$ARCHITECTURE_PAGE has no $GRAPH_START ... $GRAPH_END block."
        renderModuleGraph(graph, moduleNotes(root)) -> Unit
        else -> problems += "the module graph on $ARCHITECTURE_PAGE is stale; run ./gradlew updateArchitecture and commit the page."
    }
    val functions = sequenceProblems(root, page, problems)
    return CheckOutcome(
        problems,
        "Architecture: the graph of ${graph.dependencies.size} modules matches the build, and the $functions functions of the sequence exist.",
    )
}

/** Writes the build's module graph into docs/architecture.md; the rest of the page stays as it is. */
fun updateArchitecture(root: File, graph: ModuleGraph): CheckOutcome {
    val page = readPage(root, ARCHITECTURE_PAGE)
    val current = graphBlock(page) ?: return CheckOutcome(listOf("$ARCHITECTURE_PAGE has no $GRAPH_START ... $GRAPH_END block."), "")
    val rendered = renderModuleGraph(graph, moduleNotes(root))
    if (rendered == current) return CheckOutcome(emptyList(), "Architecture: the module graph was already current.")
    root.resolve(ARCHITECTURE_PAGE).writeText(page.replace("$GRAPH_START\n$current\n$GRAPH_END", "$GRAPH_START\n$rendered\n$GRAPH_END"))
    return CheckOutcome(emptyList(), "Architecture: wrote the graph of ${graph.dependencies.size} modules into $ARCHITECTURE_PAGE.")
}

private fun graphBlock(page: String): String? =
    if ("$GRAPH_START\n" in page && "\n$GRAPH_END" in page) page.substringAfter("$GRAPH_START\n").substringBefore("\n$GRAPH_END") else null

/**
 * Checks the hand-drawn sequence: each function its diagram names has a row in the table below it, and the file that
 * row links declares it. Returns how many functions the table names.
 */
private fun sequenceProblems(root: File, page: String, problems: MutableList<String>): Int {
    val body = section(page, SEQUENCE_HEADING)
    if (body == null) {
        problems += "$ARCHITECTURE_PAGE has no '## $SEQUENCE_HEADING' section."
        return 0
    }
    val call = Regex("""\b(\w+)\(\)""")
    val drawn = call.findAll(body.substringAfter("```mermaid\n", "").substringBefore("```")).map { it.groupValues[1] }.toSet()
    val link = Regex("""]\(([^)#]+)\)""")
    val declared = body.lines().filter { it.startsWith("|") }.flatMap { row ->
        val source = link.find(row)?.groupValues?.get(1)?.let { root.resolve("docs").resolve(it).normalize() }
        val names = codeSpans(row).mapNotNull { call.matchEntire(it)?.groupValues?.get(1) }
        for (name in names) {
            when {
                source == null || !source.isFile -> problems += "the sequence on $ARCHITECTURE_PAGE names $name() without a source file that exists."
                !declaresFunction(source.readText(), name) -> problems += "the sequence on $ARCHITECTURE_PAGE names $name(), which ${source.name} does not declare."
            }
        }
        names
    }.toSet()
    if (drawn.isEmpty()) problems += "the sequence on $ARCHITECTURE_PAGE names no function."
    (drawn - declared).forEach { problems += "the sequence on $ARCHITECTURE_PAGE draws $it(), which its table does not place in a file." }
    return declared.size
}
