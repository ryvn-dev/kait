val dataClassAllowList = layout.projectDirectory.file("gradle/data-classes.txt")
val dataClassDumps = (rootProject.extra["publishedModulePaths"] as List<*>).map { path ->
    val module = (path as String).removePrefix(":")
    layout.projectDirectory.file("$module/api/$module.api")
}

val dumpClassHeader = Regex("""^public\b[^{]*?\bclass\s+(\S+)""")
val dumpComponent1 = Regex("""^\s+public\b.*\bfun component1(-\w+)? \(""")
val dumpCopy = Regex("""^\s+public\b.*\bfun copy(-\w+)? \(""")

fun publicDataClasses(dump: File): List<String> {
    val found = mutableListOf<String>()
    var current: String? = null
    var hasComponent = false
    var hasCopy = false
    dump.readLines().forEach { line ->
        val header = dumpClassHeader.find(line)
        when {
            header != null -> {
                current = header.groupValues[1].replace('/', '.').replace('$', '.')
                hasComponent = false
                hasCopy = false
            }
            line.startsWith("}") -> {
                current?.takeIf { hasComponent && hasCopy }?.let { found += it }
                current = null
            }
            dumpComponent1.containsMatchIn(line) -> hasComponent = true
            dumpCopy.containsMatchIn(line) -> hasCopy = true
        }
    }
    return found
}

tasks.register("checkDataClasses") {
    group = "verification"
    description = "Fails when the API dump of a published module has a public data class that gradle/data-classes.txt does not list, or the list names one that is gone."
    val report = layout.buildDirectory.file("data-classes/public-data-classes.txt")
    inputs.file(dataClassAllowList).withPropertyName("allowList")
    inputs.files(dataClassDumps).withPropertyName("dumps")
    outputs.file(report)
    doLast {
        val allowed = dataClassAllowList.asFile.readLines()
            .map { it.substringBefore('#').trim() }
            .filter { it.isNotEmpty() }
        val found = dataClassDumps.flatMap { publicDataClasses(it.asFile) }.sorted()
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(found.joinToString("\n", postfix = "\n"))
        val unlisted = found - allowed.toSet()
        val stale = allowed - found.toSet()
        if (unlisted.isEmpty() && stale.isEmpty()) return@doLast
        throw GradleException(
            buildString {
                if (unlisted.isNotEmpty()) {
                    appendLine("Public data classes missing from gradle/data-classes.txt:")
                    unlisted.forEach { appendLine("  $it") }
                    appendLine(
                        "A data class cannot gain a field without breaking binary compatibility (constructor, copy, componentN). " +
                            "Make it a plain class with value equals, hashCode and toString and `with` functions (see AgentResult), " +
                            "or, when its fields are final, add it to gradle/data-classes.txt under the matching reason.",
                    )
                }
                if (stale.isNotEmpty()) {
                    appendLine("gradle/data-classes.txt lists types that are no longer public data classes; remove them:")
                    stale.forEach { appendLine("  $it") }
                }
            },
        )
    }
}
