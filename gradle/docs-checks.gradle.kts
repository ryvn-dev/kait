// Marker syntax for checkDocSnippets is described in AGENTS.md.

val docSnippetPages = files("README.md") + fileTree("docs") { include("*.md") }
val docSnippetSources = fileTree(rootDir) {
    include("examples/*/src/*/kotlin/**/*.kt", "*/src/test/kotlin/**/*.kt")
    exclude("**/build/**")
}

tasks.register("checkDocSnippets") {
    group = "verification"
    description = "Checks that every Kotlin block in README.md and docs/*.md matches a region of a compiled source file or is marked illustrative."
    inputs.files(docSnippetPages).withPropertyName("pages")
    inputs.files(docSnippetSources).withPropertyName("sources")
    val stamp = layout.buildDirectory.file("doc-snippets/checked.txt")
    outputs.file(stamp)
    val root = rootDir
    val pages = docSnippetPages
    doLast {
        val kotlinFence = Regex("^(\\s*)```(kotlin|kt|kts)(\\s.*)?$")
        val anyFence = Regex("^\\s*```")
        val snippetMarker = Regex("^<!--\\s*snippet:\\s*([^#\\s]+)(?:#(\\S+))?\\s*-->$")
        val illustrativeMarker = Regex("^<!--\\s*illustrative:\\s*(\\S.*?)\\s*-->$")
        val allowedPath = Regex("^(examples/[^/]+/src/(main|test)/kotlin/.+|[^/]+/src/test/kotlin/.+)\\.kt$")
        val regionStart = Regex("^\\s*// region (\\S+)\\s*$")
        val regionEnd = Regex("^\\s*// endregion\\s*$")
        val problems = mutableListOf<String>()
        val usedRegions = mutableSetOf<String>()
        var checked = 0
        var illustrative = 0

        fun dedent(lines: List<String>): List<String> {
            val trimmed = lines.map { it.trimEnd() }
            val indent = trimmed.filter { it.isNotBlank() }.minOfOrNull { line -> line.takeWhile { it == ' ' }.length } ?: 0
            return trimmed.map { if (it.isBlank()) "" else it.drop(indent) }.dropWhile { it.isEmpty() }.dropLastWhile { it.isEmpty() }
        }

        fun isHeader(line: String) = line.isBlank() || line.startsWith("import ") || line.startsWith("@file:") || line.startsWith("package ")

        fun expected(source: File, path: String, regions: List<String>, where: String): List<String>? {
            val lines = source.readLines()
            if (regions.isEmpty()) {
                return dedent(lines.dropWhile { isHeader(it.trim()) }.filterNot { regionStart.matches(it) || regionEnd.matches(it) })
            }
            val parts = regions.map { name ->
                usedRegions += "$path#$name"
                val starts = lines.indices.filter { regionStart.matchEntire(lines[it])?.groupValues?.get(1) == name }
                if (starts.size != 1) {
                    problems += "$where: region '$name' appears ${starts.size} times in $path (needs exactly one `// region $name`)."
                    return null
                }
                val end = (starts.single() + 1 until lines.size).firstOrNull { regionEnd.matches(lines[it]) }
                if (end == null) {
                    problems += "$where: region '$name' in $path has no `// endregion`."
                    return null
                }
                dedent(lines.subList(starts.single() + 1, end))
            }
            return parts.flatMapIndexed { index, part -> if (index == 0) part else listOf("") + part }
        }

        pages.files.sortedBy { it.path }.forEach { page ->
            val name = page.relativeTo(root).invariantSeparatorsPath
            val lines = page.readLines()
            var index = 0
            var pendingMarker: Pair<Int, String>? = null
            while (index < lines.size) {
                val line = lines[index]
                val trimmed = line.trim()
                if (snippetMarker.matches(trimmed) || illustrativeMarker.matches(trimmed)) {
                    pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin block." }
                    pendingMarker = index to trimmed
                    index++
                    continue
                }
                if (trimmed.startsWith("<!--") && ("snippet" in trimmed || "illustrative" in trimmed)) {
                    problems += "$name:${index + 1}: malformed marker: $trimmed"
                }
                val fence = kotlinFence.matchEntire(line)
                if (fence == null && anyFence.containsMatchIn(line)) {
                    pendingMarker?.let { problems += "$name:${it.first + 1}: marker is followed by a non-Kotlin block." }
                    pendingMarker = null
                    index++
                    while (index < lines.size && !anyFence.containsMatchIn(lines[index])) index++
                    index++
                    continue
                }
                if (fence == null) {
                    if (trimmed.isNotEmpty()) {
                        pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin block." }
                        pendingMarker = null
                    }
                    index++
                    continue
                }
                val where = "$name:${index + 1}"
                val body = mutableListOf<String>()
                index++
                while (index < lines.size && !anyFence.containsMatchIn(lines[index])) body += lines[index++]
                index++
                val marker = pendingMarker
                pendingMarker = null
                if (marker == null) {
                    problems += "$where: Kotlin block has no `<!-- snippet: path#region -->` or `<!-- illustrative: reason -->` marker on the line above."
                    continue
                }
                if (illustrativeMarker.matches(marker.second)) {
                    illustrative++
                    continue
                }
                val match = snippetMarker.matchEntire(marker.second)!!
                val path = match.groupValues[1]
                val regions = match.groupValues[2].split('+').filter { it.isNotEmpty() }
                val source = root.resolve(path)
                if (!allowedPath.matches(path) || !source.isFile) {
                    problems += "$where: snippet source $path must be an existing .kt file under examples/*/src/{main,test}/kotlin or */src/test/kotlin."
                    continue
                }
                val block = dedent(body)
                val header = block.takeWhile { isHeader(it) }.filter { it.isNotBlank() }
                val code = block.dropWhile { isHeader(it) }
                val sourceLines = source.readLines().map { it.trim() }
                val sourcePackage = sourceLines.firstOrNull { it.startsWith("package ") }?.removePrefix("package ")?.trim().orEmpty()
                header.forEach { headerLine ->
                    val imported = headerLine.removePrefix("import ").substringBefore(" as ").trim()
                    val samePackage = headerLine.startsWith("import ") && imported.substringBeforeLast('.') == sourcePackage
                    if (headerLine !in sourceLines && !samePackage) {
                        problems += "$where: `$headerLine` is not in $path."
                    }
                }
                val want = expected(source, path, regions, where) ?: continue
                checked++
                if (code != want) {
                    val at = (0 until maxOf(code.size, want.size)).first { code.getOrNull(it) != want.getOrNull(it) }
                    problems += "$where: block differs from $path${if (regions.isEmpty()) "" else "#" + regions.joinToString("+")} " +
                        "at block line ${header.size + at + 1}:\n    doc:    ${code.getOrNull(at) ?: "<end>"}\n    source: ${want.getOrNull(at) ?: "<end>"}"
                }
            }
            pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin block." }
        }

        root.resolve("examples/doc-snippets/src").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            file.readLines().mapNotNull { regionStart.matchEntire(it)?.groupValues?.get(1) }.forEach { region ->
                if ("$path#$region" !in usedRegions) problems += "$path: region '$region' is not used by any documentation block."
            }
        }

        if (problems.isNotEmpty()) {
            throw GradleException("checkDocSnippets found ${problems.size} problem(s):\n" + problems.joinToString("\n"))
        }
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText("$checked compiled snippets, $illustrative illustrative\n")
        logger.lifecycle("Doc snippets: $checked blocks match compiled sources, $illustrative marked illustrative.")
    }
}
