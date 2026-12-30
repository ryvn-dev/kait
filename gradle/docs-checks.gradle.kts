// Marker syntax for checkDocSnippets is described in AGENTS.md.

val docSnippetPages = files("README.md", "llms.txt", "llms-full.txt", "site/home.md", "site/llms-head.md") + fileTree("docs") { include("**/*.md") } +
    fileTree(rootDir) { include("kait*/README.md") }
val docSnippetSources = fileTree(rootDir) {
    include("examples/*/src/*/kotlin/**/*.kt", "proofs/*/src/*/kotlin/**/*.kt", "*/src/test/kotlin/**/*.kt")
    include("examples/*/src/*/java/**/*.java", "proofs/*/src/*/java/**/*.java", "*/src/test/java/**/*.java")
    exclude("**/build/**")
}

tasks.register("checkDocSnippets") {
    group = "verification"
    description = "Checks that every Kotlin and Java block in README.md, llms.txt, llms-full.txt, the pages under docs/, those in site/ and the READMEs of the modules matches a region of a compiled source file or is marked illustrative."
    inputs.files(docSnippetPages).withPropertyName("pages")
    inputs.files(docSnippetSources).withPropertyName("sources")
    val stamp = layout.buildDirectory.file("doc-snippets/checked.txt")
    outputs.file(stamp)
    val root = rootDir
    val pages = docSnippetPages
    doLast {
        val codeFence = Regex("^\\s*```(kotlin|kt|kts|java)(\\s.*)?$")
        val anyFence = Regex("^\\s*```")
        val snippetMarker = Regex("^<!--\\s*snippet:\\s*([^#\\s]+)(?:#(\\S+))?\\s*-->$")
        val illustrativeMarker = Regex("^<!--\\s*illustrative:\\s*(\\S.*?)\\s*-->$")
        val compiled = "^(?:(?:examples|proofs)/[^/]+/src/(?:main|test)|[^/]+/src/test)"
        val kotlinPath = Regex("$compiled/kotlin/.+\\.kt$")
        val javaPath = Regex("$compiled/java/.+\\.java$")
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
                    pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin or Java block." }
                    pendingMarker = index to trimmed
                    index++
                    continue
                }
                if (trimmed.startsWith("<!--") && ("snippet" in trimmed || "illustrative" in trimmed)) {
                    problems += "$name:${index + 1}: malformed marker: $trimmed"
                }
                val fence = codeFence.matchEntire(line)
                if (fence == null && anyFence.containsMatchIn(line)) {
                    pendingMarker?.let { problems += "$name:${it.first + 1}: marker is followed by a block that is neither Kotlin nor Java." }
                    pendingMarker = null
                    index++
                    while (index < lines.size && !anyFence.containsMatchIn(lines[index])) index++
                    index++
                    continue
                }
                if (fence == null) {
                    if (trimmed.isNotEmpty()) {
                        pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin or Java block." }
                        pendingMarker = null
                    }
                    index++
                    continue
                }
                val where = "$name:${index + 1}"
                val java = fence.groupValues[1] == "java"
                val body = mutableListOf<String>()
                index++
                while (index < lines.size && !anyFence.containsMatchIn(lines[index])) body += lines[index++]
                index++
                val marker = pendingMarker
                pendingMarker = null
                if (marker == null) {
                    problems += "$where: ${if (java) "Java" else "Kotlin"} block has no `<!-- snippet: path#region -->` or `<!-- illustrative: reason -->` marker on the line above."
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
                if (!(if (java) javaPath else kotlinPath).matches(path) || !source.isFile) {
                    val (extension, folder) = if (java) ".java" to "java" else ".kt" to "kotlin"
                    problems += "$where: snippet source $path must be an existing $extension file under {examples,proofs}/*/src/{main,test}/$folder or */src/test/$folder."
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
            pendingMarker?.let { problems += "$name:${it.first + 1}: marker is not followed by a Kotlin or Java block." }
        }

        root.resolve("examples/doc-snippets/src").walkTopDown().filter { it.isFile && it.extension in setOf("kt", "java") }.forEach { file ->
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

val moduleManifest = file("gradle/modules.txt")
val moduleListPages = files("docs/modules.md", "AGENTS.md", "llms.txt", "llms-full.txt")
val releasingPage = file("RELEASING.md")

/** Each library module of the build with the library modules its main code depends on. */
fun moduleDependencies(): Map<String, Set<String>> =
    rootProject.subprojects.filter { it.parent == rootProject && it.name.startsWith("kait") }.associate { module ->
        module.name to listOf("api", "implementation", "runtimeOnly").flatMap { name ->
            module.configurations.findByName(name)?.dependencies?.withType<ProjectDependency>()?.map { it.path.removePrefix(":") }.orEmpty()
        }.toSet()
    }

val platformModuleName = (rootProject.extra["platformModulePath"] as String).removePrefix(":")

/** Registers task [name], which runs [check] of the :correctness-report tool; build.gradle.kts declares its class path. */
fun registerDocsCheck(name: String, check: String, summary: String, graph: Boolean = false, configure: JavaExec.() -> Unit = {}) =
    tasks.register<JavaExec>(name) {
        group = "verification"
        description = summary
        classpath = configurations["correctnessReportClasspath"]
        mainClass.set("dev.ryvn.kait.correctness.DocsChecksKt")
        args(check, rootDir.path)
        if (graph) {
            args((moduleDependencies() - platformModuleName).toSortedMap().entries.joinToString(";") { (module, on) -> "$module=${on.sorted().joinToString(",")}" })
        }
        workingDir = rootDir
        configure()
    }

registerDocsCheck(
    "checkGuarantees",
    "guarantees",
    "Checks docs/guarantees.md against the last test results: every test class an entry names ran, passed and skipped nothing (Postgres classes aside), and its evidence level names the premises its text rests on. Run the tests first.",
) {
    mustRunAfter(rootProject.subprojects.map { it.tasks.withType<Test>() })
}
registerDocsCheck(
    "checkThreatModel",
    "threat-model",
    "Checks that docs/threat-model.md lists the guarantees of docs/guarantees.md and every test named `current behaviour ...`, and that each known hole links docs/limitations.md.",
)
registerDocsCheck(
    "checkArchitecture",
    "architecture",
    "Checks that docs/architecture.md shows the build's module graph and that every function its sequence names exists.",
    graph = true,
)
registerDocsCheck(
    "updateArchitecture",
    "update-architecture",
    "Writes the build's module graph into docs/architecture.md.",
    graph = true,
) {
    group = "documentation"
}
registerDocsCheck(
    "checkOverclaims",
    "overclaims",
    "Checks that the READMEs, the pages under docs/, the llms files and the main sources of the library modules use no phrase that claims more than tests show, outside gradle/overclaims-allow.txt.",
)
registerDocsCheck(
    "checkFirstScreen",
    "first-screen",
    "Checks that the pages FirstScreen.kt lists, docs/guarantees.md and llms.txt first, state their rules in a marked block within their first 1536 bytes.",
)
registerDocsCheck(
    "checkDisabledTests",
    "disabled-tests",
    "Checks that docs/coverage-ledger.md lists every test marked @Ignore, by its file and name, and no other.",
)
registerDocsCheck(
    "checkStoredFormats",
    "stored-formats",
    "Checks that the pages under docs/ and the llms files state the turn format, the versions of the JDBC tables, the run record format and the manifest version that the code has.",
)
registerDocsCheck(
    "checkWriteAdvice",
    "write-advice",
    "Checks that the first three KDoc lines of writeTool, durableStep, start and resume name the unknown outcome and its code, and that those of every function that declares a write, and four pages, name verifyWrites.",
)
registerDocsCheck(
    "checkToldSentences",
    "told-sentences",
    "Checks that gradle/told-sentences.txt has a line for each text that a model or the reader of a test report acts on, with the hash of its words.",
)
registerDocsCheck(
    "updateToldSentences",
    "update-told-sentences",
    "Writes gradle/told-sentences.txt anew; a text that is new or changed becomes not measured.",
) {
    group = "documentation"
}
registerDocsCheck(
    "printToldSentences",
    "print-told-sentences",
    "Prints each line of gradle/told-sentences.txt with the words of its text, {} in place of a value.",
) {
    group = "help"
}

val staticDocsChecks = listOf("checkThreatModel", "checkArchitecture", "checkOverclaims", "checkFirstScreen", "checkDisabledTests", "checkStoredFormats", "checkWriteAdvice", "checkToldSentences")
project(":correctness-report").tasks.matching { it.name == "check" }.configureEach {
    dependsOn(staticDocsChecks.map { ":$it" })
}
tasks.matching { it.name == "preflight" }.configureEach {
    dependsOn(staticDocsChecks + "checkGuarantees")
}

tasks.register("checkModuleManifest") {
    group = "verification"
    description = "Checks gradle/modules.txt against settings.gradle.kts, the published modules, the module lists in docs/modules.md, AGENTS.md, llms.txt and llms-full.txt, and the published artifacts listed in RELEASING.md."
    inputs.file(moduleManifest).withPropertyName("manifest")
    inputs.file(releasingPage).withPropertyName("releasing")
    inputs.files(moduleListPages).withPropertyName("pages")
    @Suppress("UNCHECKED_CAST")
    val published = (rootProject.extra["publishedArtifactPaths"] as Collection<String>).map { it.removePrefix(":") }.toSet()
    val projectDependencies = moduleDependencies()
    inputs.property("published", published.sorted())
    inputs.property("projectDependencies", projectDependencies.mapValues { it.value.sorted() })
    val stamp = layout.buildDirectory.file("module-manifest/checked.txt")
    outputs.file(stamp)
    val root = rootDir
    val manifestFile = moduleManifest
    val pages = moduleListPages
    val releasing = releasingPage
    doLast {
        val problems = mutableListOf<String>()
        val row = Regex("^(\\S+)\\s+(published|unpublished)\\s+(stable|experimental)$")
        val manifest = linkedMapOf<String, Pair<Boolean, Boolean>>()
        manifestFile.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { line ->
            val match = row.matchEntire(line)
            if (match == null) {
                problems += "gradle/modules.txt: cannot read `$line`; expected `<module> <published|unpublished> <stable|experimental>`."
            } else {
                val (name, publication, stability) = match.destructured
                if (manifest.put(name, (publication == "published") to (stability == "experimental")) != null) {
                    problems += "gradle/modules.txt: $name is listed twice."
                }
            }
        }
        val missing = projectDependencies.keys - manifest.keys
        val unknown = manifest.keys - projectDependencies.keys
        if (missing.isNotEmpty()) problems += "gradle/modules.txt is missing ${missing.sorted()} (included in settings.gradle.kts)."
        if (unknown.isNotEmpty()) problems += "gradle/modules.txt lists ${unknown.sorted()}, which settings.gradle.kts does not include."
        val manifestPublished = manifest.filterValues { it.first }.keys
        if (manifestPublished != published) {
            problems += "gradle/modules.txt marks ${manifestPublished.sorted()} published, but publishedArtifacts in build.gradle.kts is ${published.sorted()}."
        }
        manifestPublished.forEach { module ->
            val unpublishedDeps = projectDependencies[module].orEmpty().filter { manifest[it]?.first == false }
            if (unpublishedDeps.isNotEmpty()) problems += "$module is published but depends on unpublished ${unpublishedDeps.sorted()}."
        }

        val tableRow = Regex("^\\|\\s*`(kait[\\w-]*)`\\s*\\|")
        val bullet = Regex("^- `(kait[\\w-]*)`")
        pages.files.sortedBy { it.name }.forEach { page ->
            val name = page.relativeTo(root).invariantSeparatorsPath
            val lines = page.readLines()
            val start = lines.indexOfFirst { it.trim() == "## Modules" }
            if (start < 0) {
                problems += "$name: no `## Modules` section."
                return@forEach
            }
            val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
            val entries = mutableListOf<Pair<String, StringBuilder>>()
            for (line in lines.subList(start + 1, end)) {
                val module = (tableRow.find(line) ?: bullet.find(line))?.groupValues?.get(1)
                when {
                    module != null -> entries += module to StringBuilder(line)
                    line.startsWith("- ") || line.startsWith("|") || line.isBlank() -> entries += "" to StringBuilder()
                    entries.isNotEmpty() -> entries.last().second.append(' ').append(line.trim())
                }
            }
            val listed = entries.filter { it.first.isNotEmpty() }
            listed.groupBy { it.first }.forEach { (module, found) ->
                val expected = manifest[module]
                when {
                    expected == null -> problems += "$name: `## Modules` lists $module, which is not in gradle/modules.txt."
                    found.size > 1 -> problems += "$name: `## Modules` lists $module ${found.size} times."
                    else -> {
                        val text = found.single().second.toString().lowercase()
                        val (isPublished, isExperimental) = expected
                        if (("experimental" in text) != isExperimental) {
                            problems += "$name: the $module entry must ${if (isExperimental) "say" else "not say"} experimental (gradle/modules.txt: ${if (isExperimental) "experimental" else "stable"})."
                        }
                        if (("unpublished" in text) == isPublished) {
                            problems += "$name: the $module entry must ${if (isPublished) "not say" else "say"} unpublished (gradle/modules.txt: ${if (isPublished) "published" else "unpublished"})."
                        }
                    }
                }
            }
            (manifest.keys - listed.map { it.first }.toSet()).sorted().forEach { module ->
                problems += "$name: `## Modules` has no entry for $module."
            }
        }

        val releasingLines = releasing.readLines().map { it.trim() }
        val listStart = releasingLines.indexOf("<!-- published-artifacts:start -->")
        val listEnd = releasingLines.indexOf("<!-- published-artifacts:end -->")
        if (listStart < 0 || listEnd < listStart) {
            problems += "RELEASING.md: no `<!-- published-artifacts:start -->` ... `<!-- published-artifacts:end -->` list of published artifacts."
        } else {
            val artifactLine = Regex("^- `(kait[\\w-]*)`$")
            val block = releasingLines.subList(listStart + 1, listEnd).filter { it.isNotEmpty() }
            block.filter { !artifactLine.matches(it) }.forEach { problems += "RELEASING.md: published-artifacts list line `$it` is not `- `<artifact>``." }
            val listed = block.mapNotNull { artifactLine.matchEntire(it)?.groupValues?.get(1) }
            if (listed.size != listed.toSet().size || listed.toSet() != manifestPublished) {
                problems += "RELEASING.md lists published artifacts $listed, but gradle/modules.txt publishes ${manifestPublished.sorted()}."
            }
        }

        if (problems.isNotEmpty()) {
            throw GradleException("checkModuleManifest found ${problems.size} problem(s):\n" + problems.joinToString("\n"))
        }
        stamp.get().asFile.apply { parentFile.mkdirs() }.writeText(manifest.entries.joinToString("\n", postfix = "\n") { "${it.key} ${it.value}" })
        logger.lifecycle("Module manifest: ${manifest.size} modules match settings, publishing, ${pages.files.size} module lists, and the RELEASING.md artifact list.")
    }
}

tasks.register("checkDocsServerVersion") {
    group = "verification"
    description = "Checks that the npm package of the docs server has the version of this build in site/docs-server/package.json and package-lock.json."
    val release = version.toString()
    val manifest = file("site/docs-server/package.json")
    val lock = file("site/docs-server/package-lock.json")
    inputs.files(manifest, lock)
    inputs.property("release", release)
    doLast {
        fun read(json: File) = groovy.json.JsonSlurper().parse(json) as Map<*, *>
        val locked = read(lock)
        val stated = setOf(read(manifest)["version"], locked["version"], ((locked["packages"] as Map<*, *>)[""] as Map<*, *>)["version"])
        if (stated != setOf(release)) {
            throw GradleException(
                "site/docs-server/package.json and package-lock.json have version ${stated.joinToString()}, but build.gradle.kts has $release, " +
                    "and the npm package is published under Kait's version. Run: npm --prefix site/docs-server version $release --no-git-tag-version --allow-same-version",
            )
        }
        logger.lifecycle("Docs server: its npm package has version $release, the version of this build.")
    }
}
