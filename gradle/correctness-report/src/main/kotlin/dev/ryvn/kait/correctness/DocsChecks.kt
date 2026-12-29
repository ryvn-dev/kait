package dev.ryvn.kait.correctness

import java.io.File
import kotlin.system.exitProcess

/** What a check found: [problems] fail it, [summary] is the line it prints when there are none. */
class CheckOutcome(val problems: List<String>, val summary: String)

/**
 * Runs the docs check named by args[0] on the repository at args[1]; the two architecture commands take the build's
 * module graph as args[2]. Exits 1 after printing every problem.
 */
fun main(args: Array<String>) {
    require(args.size in 2..3) { "usage: DocsChecks <check> <repository root> [module graph]" }
    val root = File(args[1])
    val graph = { ModuleGraph.parse(requireNotNull(args.getOrNull(2)) { "${args[0]} needs the module graph" }) }
    val outcome = when (args[0]) {
        "guarantees" -> checkGuarantees(root)
        "threat-model" -> checkThreatModel(root)
        "architecture" -> checkArchitecture(root, graph())
        "update-architecture" -> updateArchitecture(root, graph())
        "overclaims" -> checkOverclaims(root)
        "first-screen" -> checkFirstScreen(root)
        "disabled-tests" -> checkDisabledTests(root)
        "stored-formats" -> checkStoredFormats(root)
        "write-advice" -> checkWriteAdvice(root)
        "told-sentences" -> checkToldSentences(root)
        "update-told-sentences" -> updateToldSentences(root)
        "print-told-sentences" -> printToldSentences(root)
        else -> throw IllegalArgumentException("unknown docs check '${args[0]}'")
    }
    if (outcome.problems.isEmpty()) {
        println(outcome.summary)
        return
    }
    System.err.println("${args[0]}: ${outcome.problems.size} problem(s):")
    outcome.problems.forEach { System.err.println("- $it") }
    exitProcess(1)
}

/** A page's text with its line ends normalised. */
internal fun readPage(root: File, path: String): String = root.resolve(path).readText().replace("\r\n", "\n")

/** The body of the `## [heading]` section of [page], or null when the page has none. */
internal fun section(page: String, heading: String): String? {
    val start = "\n## $heading\n"
    return if (start in page) page.substringAfter(start).substringBefore("\n## ") else null
}

/** The `- ` bullets of [body], each on one line. */
internal fun bullets(body: String): List<String> {
    val found = mutableListOf<StringBuilder>()
    var open = false
    for (line in body.lines()) {
        when {
            line.startsWith("- ") -> {
                found += StringBuilder(line.drop(2).trim())
                open = true
            }
            open && line.startsWith("  ") && line.isNotBlank() -> found.last().append(' ').append(line.trim())
            else -> open = false
        }
    }
    return found.map { it.toString() }
}

/** The code spans of [text], without their backticks. */
internal fun codeSpans(text: String): List<String> = Regex("`([^`]+)`").findAll(text).map { it.groupValues[1] }.toList()

/** Whether [source] declares a function called [name]. */
internal fun declaresFunction(source: String, name: String): Boolean =
    Regex("""\bfun\b[^(=]*?\b${Regex.escape(name)}\s*\(""").containsMatchIn(source)

/** The anchor GitHub gives a heading. */
internal fun anchorOf(heading: String): String =
    heading.replace("`", "").trim().lowercase()
        .filter { it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' }
        .replace(' ', '-')

private val generatedDirectories = setOf("build", ".gradle", ".git", ".kotlin", "node_modules")

/** Every Kotlin file under [root], build output excluded, in path order. */
internal fun kotlinFiles(root: File): List<File> = sourceFiles(root, "kt")

/** Every file under [root] with one of [extensions], build output excluded, in path order. */
internal fun sourceFiles(root: File, vararg extensions: String): List<File> =
    root.walkTopDown().onEnter { it.name !in generatedDirectories }
        .filter { it.isFile && it.extension in extensions }
        .sortedBy { it.invariantSeparatorsPath }
        .toList()
