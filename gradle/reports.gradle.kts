import java.util.Locale
import java.util.Properties
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.w3c.dom.Element

val libraryModules = listOf(":kait-api", ":kait-core", ":kait-middleware", ":kait-openai", ":kait-ktor", ":kait-test")
@Suppress("UNCHECKED_CAST")
val declarationBudgetModules = rootProject.extra["declarationBudgetModules"] as List<String>
val reliabilityModules = listOf(":kait-api", ":kait-core", ":kait-middleware", ":kait-openai", ":kait-ktor", ":kait-mcp", ":kait-test", ":kait-store-jdbc")
val reliabilityClassPatterns = listOf("Contract", "Middleware", "Stream", "Retry", "Timeout", "Cancel")
val matchedOnly = "matched only"
val characterizationPrefix = "current behaviour"

data class TestCase(val module: String, val className: String, val name: String, val skipped: Boolean, val notRunHere: Boolean = false)

data class TestTotals(val tests: Int, val failures: Int, val skipped: Int)

fun testResultFiles(module: Project): List<File> =
    module.layout.buildDirectory.dir("test-results/test").get().asFile
        .listFiles { file -> file.name.startsWith("TEST-") && file.name.endsWith(".xml") }
        ?.sortedBy { it.name }
        .orEmpty()

fun parseXml(file: File): Element {
    val factory = DocumentBuilderFactory.newInstance()
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
    return factory.newDocumentBuilder().parse(file).documentElement
}

fun testTotals(module: Project): TestTotals? {
    val files = testResultFiles(module)
    if (files.isEmpty()) return null
    val suites = files.map(::parseXml)
    fun sum(attribute: String) = suites.sumOf { it.getAttribute(attribute).toIntOrNull() ?: 0 }
    return TestTotals(sum("tests"), sum("failures") + sum("errors"), sum("skipped"))
}

fun testCases(module: Project): List<TestCase> =
    testResultFiles(module).flatMap { file ->
        val cases = parseXml(file).getElementsByTagName("testcase")
        (0 until cases.length).map { index ->
            val case = cases.item(index) as Element
            TestCase(
                module.name,
                case.getAttribute("classname"),
                case.getAttribute("name").removeSuffix("()"),
                skipped = case.getElementsByTagName("skipped").length > 0,
                // A failed assumption (for example, no database configured) is not a disabled test.
                notRunHere = (0 until case.getElementsByTagName("skipped").length).any {
                    (case.getElementsByTagName("skipped").item(it) as Element).getAttribute("type").endsWith("TestAbortedException")
                },
            )
        }
    }

fun guarantee(testName: String): String =
    if (' ' in testName) testName
    else testName.split(Regex("(?<=[a-z0-9])(?=[A-Z])")).joinToString(" ") { it.lowercase(Locale.ROOT) }

fun kilobytes(bytes: Long): String = String.format(Locale.ROOT, "%.1f KB", bytes / 1024.0)

fun megabytes(bytes: Long): String = String.format(Locale.ROOT, "%.2f MB", bytes / (1024.0 * 1024.0))

configure(subprojects.filter { it.path in libraryModules }) {
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        val runtimeClasspath = configurations.named("runtimeClasspath")
        val rootComponent = runtimeClasspath.flatMap { it.incoming.resolutionResult.rootComponent }
        val runtimeFiles = runtimeClasspath.map { it.incoming.artifacts.artifactFiles }
        val jarFile = tasks.named<Jar>("jar").flatMap { it.archiveFile }
        val mainSources = fileTree("src/main") { include("**/*.kt", "**/*.java") }
        val dataFile = layout.buildDirectory.file("scorecard/data.properties")

        tasks.register("scorecardData") {
            description = "Collects runtime dependencies, jar size and main source size for the scorecard."
            inputs.files(runtimeFiles).withPropertyName("runtimeFiles")
            inputs.file(jarFile).withPropertyName("jar")
            inputs.files(mainSources).withPropertyName("mainSources")
            outputs.file(dataFile)
            doLast {
                val direct = rootComponent.get().dependencies
                    .filterIsInstance<ResolvedDependencyResult>()
                    .filterNot { it.isConstraint }
                    .map { dependency ->
                        when (val id = dependency.selected.id) {
                            is ModuleComponentIdentifier -> "${id.group}:${id.module}:${id.version}"
                            is ProjectComponentIdentifier -> "project ${id.projectPath}"
                            else -> id.displayName
                        }
                    }
                    .distinct()
                    .sorted()
                val jars = runtimeFiles.get().files
                val sources = mainSources.files
                val data = Properties()
                data["directDependencies"] = direct.joinToString(";")
                data["runtimeJars"] = jars.size.toString()
                data["runtimeBytes"] = jars.sumOf { it.length() }.toString()
                data["jarBytes"] = jarFile.get().asFile.length().toString()
                data["mainFiles"] = sources.size.toString()
                data["mainLines"] = sources.sumOf { file -> file.useLines { it.count() } }.toString()
                val out = dataFile.get().asFile
                out.parentFile.mkdirs()
                out.writer().use { data.store(it, null) }
            }
        }
    }
}

tasks.register("scorecard") {
    group = "reporting"
    description = "Writes build/reports/scorecard.md: runtime dependencies, jar size, source size, test counts and the kait-core public surface."
    val report = layout.buildDirectory.file("reports/scorecard.md")
    val modules = libraryModules.map { project(it) }
    dependsOn(libraryModules.map { "$it:scorecardData" })
    dependsOn(declarationBudgetModules.map { "$it:checkCoreBudget" })
    mustRunAfter(libraryModules.map { "$it:test" })
    outputs.file(report)
    outputs.upToDateWhen { false }
    doLast {
        val declarationCounts = declarationBudgetModules.map { project(it) }.map { module ->
            module.name to module.layout.buildDirectory.file("core-budget/public-declarations.txt").get().asFile
                .readLines().count { it.isNotBlank() }
        }
        val markdown = buildString {
            appendLine("# Kait scorecard")
            appendLine()
            appendLine("| Module | Jar | Main files | Main lines | Tests | Failed | Skipped | Runtime classpath |")
            appendLine("|---|---:|---:|---:|---:|---:|---:|---:|")
            modules.forEach { module ->
                val data = Properties().apply {
                    module.layout.buildDirectory.file("scorecard/data.properties").get().asFile.reader().use { load(it) }
                }
                val totals = testTotals(module)
                val tests = totals?.let { listOf(it.tests, it.failures, it.skipped).joinToString(" | ") } ?: "not run | - | -"
                appendLine(
                    "| ${module.name} | ${kilobytes(data.getProperty("jarBytes").toLong())} | ${data.getProperty("mainFiles")} | " +
                        "${data.getProperty("mainLines")} | $tests | ${data.getProperty("runtimeJars")} jars, ${megabytes(data.getProperty("runtimeBytes").toLong())} |",
                )
            }
            appendLine()
            declarationCounts.forEach { (name, count) ->
                appendLine("$name public top-level declarations: $count (from $name/api/$name.api)")
            }
            appendLine()
            appendLine("## Direct runtime dependencies")
            appendLine()
            modules.forEach { module ->
                val data = Properties().apply {
                    module.layout.buildDirectory.file("scorecard/data.properties").get().asFile.reader().use { load(it) }
                }
                val direct = data.getProperty("directDependencies").split(';').filter { it.isNotBlank() }
                appendLine("- ${module.name}: ${direct.joinToString(", ").ifEmpty { "none" }}")
            }
        }
        val out = report.get().asFile
        out.parentFile.mkdirs()
        out.writeText(markdown)
        logger.lifecycle(markdown)
        logger.lifecycle("Scorecard written to ${out.relativeTo(rootDir).invariantSeparatorsPath}")
    }
}

tasks.register("reliabilityTable") {
    group = "reporting"
    description = "Writes build/reports/reliability.md: contract and failure-mode tests grouped by scenario, using gradle/reliability-scenarios.txt. Disabled tests are listed as known gaps and 'current behaviour' tests are left out: neither is a guarantee."
    val mappingFile = layout.projectDirectory.file("gradle/reliability-scenarios.txt")
    val report = layout.buildDirectory.file("reports/reliability.md")
    val modules = reliabilityModules.map { project(it) }
    dependsOn(reliabilityModules.map { "$it:test" })
    inputs.file(mappingFile).withPropertyName("mapping")
    outputs.file(report)
    outputs.upToDateWhen { false }
    doLast {
        val scenarios = linkedMapOf<String, Regex>()
        val classes = linkedMapOf<String, String>()
        mappingFile.asFile.readLines().map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { index, line ->
            val key = line.substringBefore(" = ", "")
            val value = line.substringAfter(" = ", "")
            when {
                key.startsWith("scenario ") -> scenarios[key.removePrefix("scenario ").trim()] = Regex(value, RegexOption.IGNORE_CASE)
                key.startsWith("class ") -> classes[key.removePrefix("class ").trim()] = value.trim()
                else -> throw GradleException("gradle/reliability-scenarios.txt line ${index + 1} is not 'scenario <name> = <regex>' or 'class <fully qualified test class> = <scenario or $matchedOnly>': $line")
            }
        }
        classes.filterValues { it != matchedOnly && it !in scenarios }.forEach { (className, scenario) ->
            throw GradleException("gradle/reliability-scenarios.txt maps $className to unknown scenario '$scenario'. Use one of: ${scenarios.keys.joinToString()} or $matchedOnly.")
        }
        val cases = modules.flatMap(::testCases)
        if (cases.isEmpty()) throw GradleException("No test results found for ${reliabilityModules.joinToString()}. Run the tests first.")
        val testClasses = cases.map { it.className }.toSortedSet()
        val unmapped = testClasses.filter { className ->
            val simpleName = className.substringAfterLast('.')
            className !in classes && reliabilityClassPatterns.any { it in simpleName }
        }
        if (unmapped.isNotEmpty()) {
            throw GradleException(
                "Reliability test classes are not mapped to a scenario: ${unmapped.joinToString()}. " +
                    "Add a line 'class <name> = <scenario or $matchedOnly>' to gradle/reliability-scenarios.txt for each.",
            )
        }
        val stale = classes.keys.filter { it !in testClasses }
        if (stale.isNotEmpty()) {
            throw GradleException("gradle/reliability-scenarios.txt maps test classes that have no test results: ${stale.joinToString()}. Remove or rename those lines.")
        }
        val mapped = cases.filter { it.className in classes }
        val notRun = mapped.filter { it.notRunHere }
        val gaps = mapped.filter { it.skipped && !it.notRunHere }.sortedWith(compareBy({ it.className }, { it.name }))
        val rows = mapped.filter { !it.skipped && !it.name.startsWith(characterizationPrefix) }.mapNotNull { case ->
            val text = guarantee(case.name)
            val scenario = scenarios.entries.firstOrNull { it.value.containsMatchIn(text) }?.key
                ?: classes.getValue(case.className).takeIf { it != matchedOnly }
            scenario?.let { Triple(it, text, "${case.className.substringAfterLast('.')} (${case.module})") }
        }
        val grouped = scenarios.keys.associateWith { scenario -> rows.filter { it.first == scenario }.sortedWith(compareBy({ it.third }, { it.second })) }
        val markdown = buildString {
            appendLine("# Kait reliability table")
            appendLine()
            appendLine("Contract and failure-mode tests in ${reliabilityModules.joinToString { it.removePrefix(":") }}, grouped by scenario. Mapping: gradle/reliability-scenarios.txt.")
            appendLine()
            appendLine("| Scenario | Tests |")
            appendLine("|---|---:|")
            grouped.forEach { (scenario, list) -> appendLine("| $scenario | ${list.size} |") }
            appendLine("| total | ${rows.size} |")
            appendLine()
            appendLine("| Scenario | Guarantee | Test class |")
            appendLine("|---|---|---|")
            grouped.forEach { (scenario, list) ->
                if (list.isEmpty()) appendLine("| $scenario | no test | - |")
                list.forEach { appendLine("| ${it.first} | ${it.second.replace("|", "\\|")} | ${it.third} |") }
            }
            appendLine()
            appendLine("## Known gaps")
            appendLine()
            appendLine("Disabled tests: the decided behaviour, not yet true. They are not counted above.")
            appendLine()
            if (gaps.isEmpty()) {
                appendLine("None.")
            } else {
                appendLine("| Test | Test class |")
                appendLine("|---|---|")
                gaps.forEach { appendLine("| ${guarantee(it.name).replace("|", "\\|")} | ${it.className.substringAfterLast('.')} (${it.module}) |") }
            }
        }
        val environmentNote = if (notRun.isEmpty()) "" else buildString {
            appendLine()
            appendLine("## Not run in this environment")
            appendLine()
            appendLine("Tests that need an external service this build did not have. They are neither counted above nor known gaps.")
            appendLine()
            appendLine("| Test class | Tests |")
            appendLine("|---|---|")
            notRun.groupBy { it.className.substringAfterLast('.') + " (" + it.module + ")" }.toSortedMap()
                .forEach { (name, list) -> appendLine("| $name | ${list.size} |") }
        }
        val out = report.get().asFile
        out.parentFile.mkdirs()
        out.writeText(markdown + environmentNote)
        logger.lifecycle(grouped.entries.joinToString("\n") { "${it.key}: ${it.value.size}" })
        logger.lifecycle("Reliability table written to ${out.relativeTo(rootDir).invariantSeparatorsPath} (${rows.size} rows, ${gaps.size} known gaps, ${notRun.size} not run in this environment)")
    }
}
