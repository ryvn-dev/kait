// The documentation site, described in site/README.md. Its text is the pages under docs/ and the home page in site/.

import groovy.json.JsonSlurper
import java.net.URI
import javax.inject.Inject
import org.gradle.process.ExecOperations

interface SiteServices {
    @get:Inject
    val exec: ExecOperations

    @get:Inject
    val files: FileSystemOperations

    @get:Inject
    val archives: ArchiveOperations
}

/** A `##` section of a page under docs/, or the text above the first one, with the [code] in it. */
class DocsSection(val address: String, val title: String, val weight: Int, val code: String)

/** Where the API reference has a name: at the top level of a package, or [inside] a builder's block. */
class ApiPlace(val module: String, val qualifiedName: String, val inside: String?, val address: String)

val repositoryUrl = "https://github.com/ryvn-dev/kait"

/** The repository's files as released: what the site describes, whatever `main` holds by then. */
val releasedFiles = "$repositoryUrl/blob/v$version"

/** Where the site is published. A page under docs/ that links to this address means a page the build makes. */
val publishedSite = "https://ryvn-dev.github.io/kait/"
val siteUrl = providers.gradleProperty("siteUrl").orElse(publishedSite).map { it.trimEnd('/') + "/" }
val sitePython = providers.gradleProperty("sitePython").orElse("python3")

/** The server that lets a coding agent read the site. docs/guide/coding-agents.md states it in full, and the build checks that it is this one. */
val docsServer = "https://kait-docs.ryvn-dev.workers.dev/mcp"

// Built under the path it is served from, so that build/site can be served as it is.
val siteOutput = layout.buildDirectory.dir(siteUrl.map { "site/" + URI(it).path.trim('/') })
val siteSourcesDir = layout.buildDirectory.dir("site-sources")
val siteToolsDir = layout.buildDirectory.dir("site-tools")

val mermaidJar: Configuration = configurations.create("siteMermaid") {
    isCanBeConsumed = false
    isTransitive = false
}
val catalog = the<VersionCatalogsExtension>().named("libs")
dependencies { mermaidJar(catalog.findLibrary("mermaid").get()) }

val siteTools = tasks.register("siteTools") {
    description = "Installs the tools pinned in site/requirements.txt into a virtual environment in build/site-tools."
    val services = objects.newInstance<SiteServices>()
    val requirements = file("site/requirements.txt")
    val python = sitePython
    val tools = siteToolsDir
    inputs.file(requirements)
    inputs.property("python", python)
    outputs.file(tools.map { it.file("pyvenv.cfg") })
    doLast {
        val directory = tools.get().asFile
        services.exec.exec { commandLine(python.get(), "-m", "venv", "--clear", directory.path) }
        services.exec.exec {
            commandLine(
                directory.resolve("bin/python").path, "-m", "pip", "install", "--disable-pip-version-check", "--quiet",
                "--require-hashes", "--no-deps", "--only-binary", ":all:", "--requirement", requirements.path,
            )
        }
    }
}

val siteApiNames = tasks.register("siteApiNames") {
    description = "Writes the page \"API by name\" from the API reference: one heading for each name, so that a search finds it, with its import, what it is, and the section of docs/ that explains it."
    dependsOn("apiDocs")
    val apiReference = layout.buildDirectory.dir("api-docs").get().asFile
    val docs = file("docs")
    val published = publishedSite
    val page = layout.buildDirectory.file("site-api-names/api-by-name.md").get().asFile
    // Where to read about a name, for those whose best section is not the one whose code has them most often; "" is for none.
    val explainedIn = mapOf(
        "add" to "",
        "Agent" to "guide/memory.md#typed-per-request-context",
        "AgentListener" to "production.md#production-middleware",
        "AgentState" to "production.md#advanced-middleware-hooks",
        "build" to "",
        "Checkpointer" to "guide/memory.md#conversation-memory",
        "checkpointer" to "guide/memory.md#conversation-memory",
        "ChatModel" to "guide/models.md",
        "clock" to "guide/testing.md",
        "createAgent" to "quickstart.md#your-first-agent",
        "ExecutionStore" to "stores.md#execution-store",
        "executionStore" to "stores.md#execution-store",
        "ExperimentalKaitApi" to "compatibility.md#stable-and-experimental-api",
        "FakeModel" to "guide/testing.md",
        "InMemoryCheckpointer" to "guide/memory.md#conversation-memory",
        "InMemoryExecutionStore" to "stores.md#execution-store",
        "listenerMiddleware" to "production.md#production-middleware",
        "OpenAiChatModel" to "guide/models.md#openai-and-compatible-servers",
        "pendingApprovals" to "approval-in-the-loop.md#how-to-decide-and-resume",
        "readTool" to "guide/tools.md#a-read-tool",
        "requireApproval" to "guide/approval.md#ask-when-a-limit-is-passed",
        "resume" to "guide/approval.md#start-decide-resume",
        "searchMoves" to "guide/search-moves.md",
        "SimpleAgent" to "quickstart.md#your-first-agent",
        "stream" to "guide/streaming.md#stream-tokens-and-tool-events",
        "systemPrompt" to "quickstart.md#ask-a-real-model",
        "ToolCallRecord" to "production.md#production-middleware",
        "ToolRetryPolicy" to "recipes/retry-a-tool-call.md",
        "tools" to "guide/tools.md",
        "verifyWrites" to "guide/verify.md",
        "writeTool" to "guide/tools.md#a-write-tool",
    )
    inputs.dir(apiReference)
    inputs.dir(docs)
    inputs.property("explainedIn", explainedIn)
    outputs.file(page)
    doLast {
        // These name much of the API and explain little of it.
        val listsOfNames = setOf("errors.md", "compatibility.md", "limitations.md", "guarantees.md", "threat-model.md", "threat-model-details.md", "architecture.md", "coverage-ledger.md", "acceptance-scenarios.md")
        val inCode = Regex("""(?s)```kotlin.*?```|`[^`\n]+`""")
        val sections = docs.walk().filter { it.extension == "md" && it.name != "README.md" }.sortedBy { it.path }.flatMap { file ->
            val path = file.relativeTo(docs).invariantSeparatorsPath
            val weight = if (path in listsOfNames) 0 else if (path.startsWith("guide/") || path.startsWith("recipes/")) 3 else 1
            val text = file.readText()
            val title = text.lineSequence().first().removePrefix("# ")
            text.split(Regex("(?m)^(?=## )")).map { part ->
                val heading = part.lineSequence().first().takeIf { it.startsWith("## ") }?.removePrefix("## ")
                val anchor = heading?.lowercase()?.filter { it.isLetterOrDigit() || it in " -_" }?.replace(' ', '-')
                DocsSection(path + anchor?.let { "#$it" }.orEmpty(), listOfNotNull(title, heading?.replace("`", "")).joinToString(": "), weight, inCode.findAll(part).joinToString("\n") { it.value })
            }
        }

        val builders = mapOf("-agent-builder" to "createAgent { }", "-tools-builder" to "tools { }")
        val topLevel = Regex("""(kait[^/]*)/[^/]+/(?:[^/]+\.html|-[^/]+/index\.html)""")
        val member = Regex("""(kait[^/]*)/[^/]+/(-agent-builder|-tools-builder)/[a-z][^/]*\.html""")
        @Suppress("UNCHECKED_CAST")
        val places = (JsonSlurper().parse(apiReference.resolve("scripts/pages.json")) as List<Map<String, Any>>).mapNotNull { entry ->
            val address = entry.getValue("location").toString()
            val name = entry.getValue("description").toString()
            val builder = member.matchEntire(address)?.groupValues?.get(2)
            if (builder == null && (!topLevel.matches(address) || address.substringAfterLast('/') == "index.html" && address.count { it == '/' } == 2)) return@mapNotNull null
            if (builder != null && address.endsWith("/index.html")) return@mapNotNull null
            name.substringAfterLast('.') to ApiPlace(address.substringBefore('/'), name, builders[builder], address)
        }.distinct().groupBy({ it.first }, { it.second }).mapValues { (_, found) -> found.distinctBy { it.address } }.toSortedMap(compareBy<String> { it.lowercase() }.thenBy { it })

        fun plain(html: String) = html.replace("</div>", " ").replace(Regex("<[^>]+>"), "").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&nbsp;", " ").replace("&amp;", "&").replace(Regex("\\s+"), " ").trim()
        fun firstSentence(html: String) = Regex("""<p class="paragraph">(.*?)</p>""", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1)?.let { paragraph ->
            val marked = plain(paragraph.replace(Regex("""<code[^>]*>(.*?)</code>"""), "`$1`"))
                .split('`').mapIndexed { index, part -> if (index % 2 == 1) part else part.replace(Regex("[*_\\[]")) { "\\" + it.value } }.joinToString("`")
                .replace(Regex("^Experimental[:.] (.)")) { it.groupValues[1].uppercase() }
            Regex("""^.*?[.:!?](?<!e\.g\.|i\.e\.|\.\.\.)(?= |$)""").find(marked)?.value?.replace(Regex(":$"), ".") ?: "$marked."
        }?.replace(Regex("""KAIT-E\d{3}""")) { "[${it.value}](${docs.relativeTo(page.parentFile).invariantSeparatorsPath}/errors.md#${it.value.lowercase()})" }

        val text = StringBuilder("# API by name\n\nThe names you import, and what you can write inside `createAgent { }` and `tools { }`, from A to Z. Each one leads to the page that explains it and to its entry in the [API reference](${published}api/), which has every member and parameter.\n\n")
        places.keys.map { it.first().uppercaseChar() }.distinct().joinTo(text, " · ", postfix = "\n") { letter ->
            "[$letter](#${places.keys.first { it.first().uppercaseChar() == letter }.lowercase()})"
        }
        val unexplained = mutableListOf<String>()
        (explainedIn.keys - places.keys).forEach { throw GradleException("siteApiNames: explainedIn has $it, which is no name of the API reference.") }
        places.forEach { (name, found) ->
            text.append("\n## $name\n\n")
            found.sortedBy { it.module == "kait-api" && found.size > 1 }.forEach { place ->
                val html = apiReference.resolve(place.address).readText().substringAfter("class=\"cover").substringBefore("<h2")
                val symbols = html.split("<div class=\"symbol monospace\">").drop(1).map { plain(it.substringBefore("source-link-wrapper").substringBefore("<p class=\"paragraph\">")) }
                val kind = Regex("""\b(fun|val|var|class|interface|object|typealias)\b(?! ?=)""").find(symbols.first().replace(Regex("""@\w+(\(.*?\))?"""), ""))?.value
                val what = when (kind) {
                    "fun" -> "Function"
                    "val", "var" -> "Property"
                    "typealias" -> "Type alias"
                    else -> kind.orEmpty().replaceFirstChar(Char::uppercase)
                }
                val where = place.inside?.let { "inside `$it`" } ?: "`import ${place.qualifiedName}`"
                val experimental = if (symbols.all { "@ExperimentalKaitApi" in it }) ", experimental" else ""
                text.append("$what in `${place.module}`$experimental, $where. ${firstSentence(html).orEmpty()}".trim()).append("\n\n")
            }
            // Inside a builder a name is often an ordinary word, such as `timeout`: count it only where it is set or called.
            val word = Regex("""(?<![A-Za-z0-9])$name""" + if (found.all { it.inside != null }) """ ?[=({<]""" else "(?![A-Za-z0-9])")
            val best = sections.map { it to it.weight * word.findAll(it.code).count() }.maxByOrNull { it.second }?.takeIf { it.second > 0 }?.first
            val wanted = explainedIn[name]
            val section = if (wanted == null) best else sections.firstOrNull { it.address == wanted }
            if (section == null && !wanted.isNullOrEmpty()) throw GradleException("siteApiNames: $wanted, for $name, is no section of docs/.")
            if (section == null) unexplained += name
            val explained = section?.let { "Explained in [${it.title}](${docs.relativeTo(page.parentFile).invariantSeparatorsPath}/${it.address}). " }.orEmpty()
            text.append(explained + "Reference: " + found.joinToString(", ") { "[`$name` in ${it.module}](${published}api/${it.address})" } + ".\n")
        }
        page.apply { parentFile.mkdirs() }.writeText(text.toString())
        logger.lifecycle("API by name: ${places.size} names, ${unexplained.size} without a page that explains them: ${unexplained.joinToString()}.")
    }
}

val siteSources = tasks.register("siteSources") {
    description = "Writes the site's pages to build/site-sources from site/home.md and docs/, as pages for the site and as Markdown for coding agents, with the menu of docs/README.md and links that leave the site pointing to GitHub."
    val services = objects.newInstance<SiteServices>()
    val root = rootDir
    val docs = file("docs")
    val home = file("site/home.md")
    val index = file("docs/README.md")
    val agentsHead = file("site/llms-head.md")
    val agentsPage = file("docs/guide/coding-agents.md")
    val server = docsServer
    val shortSummary = file("llms.txt")
    val fullSummary = file("llms-full.txt")
    val settings = file("site/mkdocs.yml")
    val theme = file("site/theme")
    val mermaid = files(mermaidJar)
    val url = siteUrl
    val release = version.toString()
    val repository = repositoryUrl
    val released = releasedFiles
    val published = publishedSite
    val target = siteSourcesDir
    val apiNames = files(siteApiNames)
    inputs.files(home, agentsHead, shortSummary, fullSummary, settings, mermaid, apiNames)
    inputs.dir(docs)
    inputs.dir(theme)
    inputs.property("url", url)
    inputs.property("release", release)
    inputs.property("server", server)
    outputs.dir(target)
    doLast {
        val problems = linkedSetOf<String>()
        fun name(file: File) = file.relativeTo(root).invariantSeparatorsPath
        val staged = docs.walk().filter { it.isFile }.associateWith { it.relativeTo(docs).invariantSeparatorsPath } +
            mapOf(home to "index.md", index to "documentation.md", apiNames.singleFile to "api-by-name.md")
        val pages = staged.filterKeys { it.extension == "md" }
        val made = mapOf(published + "api/" to "api/index.html", published + "api-by-name/" to "api-by-name.md")

        val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
        val link = Regex("""(?<=]\()([^)\s]+)(?=\))""")
        val fence = Regex("^\\s*```")
        val shallow = Regex("^ {2,3}([-*+] |\\d+\\. |```)")
        val comment = Regex("^\\s*<!--.*-->\\s*$")
        val tab = Regex("^=== \"(.+)\"$")

        /** Where the Markdown of the page at [path] is on the site: beside the page, at `<page>/index.md`. */
        fun markdownPath(path: String) = if (path.endsWith("index.md")) path else path.removeSuffix(".md") + "/index.md"
        fun address(path: String) = url.get() + if (path.endsWith(".md")) markdownPath(path) else path

        fun siteLink(page: File, line: Int, destination: String, forAgents: Boolean): String {
            if (destination.startsWith(published)) return (if (forAgents) url.get() else URI(url.get()).path) + destination.removePrefix(published)
            if (destination.startsWith("#") || scheme.containsMatchIn(destination)) return destination
            val file = page.parentFile.resolve(destination.substringBefore('#')).normalize()
            val fragment = destination.substring(destination.substringBefore('#').length)
            staged[file]?.let {
                val from = File(staged[page].orEmpty()).parentFile ?: File("")
                return (if (forAgents) address(it) else File(it).relativeTo(from).invariantSeparatorsPath) + fragment
            }
            if (!file.exists() || !file.startsWith(root)) problems += "${name(page)}:$line: link to $destination, which does not exist."
            return (if (file.isDirectory) released.replace("/blob/", "/tree/") else released) + "/${name(file)}$fragment"
        }

        /** The text of [page] for the site, or for coding agents: with full addresses, and without comments and tabs. */
        fun rendered(page: File, forAgents: Boolean): String {
            var fenced = false
            var tabbed = false
            return page.readText().replace("@version@", release).replace("@site@", url.get()).trimEnd().lines().mapIndexedNotNull { at, line ->
                val opens = fence.containsMatchIn(line)
                if (!fenced && shallow.containsMatchIn(line)) {
                    problems += "${name(page)}:${at + 1}: indent what is nested in a list by four spaces; the site does not nest it with fewer."
                }
                if (forAgents && !fenced && comment.matches(line)) return@mapIndexedNotNull null
                val text = if (fenced || opens) line else link.replace(line) { siteLink(page, at + 1, it.value, forAgents) }
                if (opens) fenced = !fenced
                if (!forAgents) return@mapIndexedNotNull text
                val label = tab.find(line)
                tabbed = label != null || tabbed && (line.isBlank() || line.startsWith("    "))
                if (label != null) "**${label.groupValues[1]}**" else if (tabbed) text.removePrefix("    ") else text
            }.joinToString("\n", postfix = "\n")
        }

        // What the site says about each page, by the page's path in it: a sentence, and settings of the theme.
        val descriptions = mutableMapOf(
            "index.md" to "A Kotlin library for building AI agents: how to install it, a first agent, and where to read on.",
            "documentation.md" to "Every page of the Kait documentation, with one sentence each.",
        )
        val pageSettings = mutableMapOf("index.md" to "hide: [navigation, toc]\n", "documentation.md" to "search: { exclude: true }\n", "api-by-name.md" to "hide: [toc]\n")
        val menu = StringBuilder("nav:\n  - \"Home\": index.md\n")
        val evidence = "Evidence"
        // The same list for coding agents, in the format of https://llmstxt.org/: groups of one level, and "Optional" for what can wait.
        val agentsList = StringBuilder()
        val heading = Regex("^(##|###) (.+)$")
        val entry = Regex("""^- \[(.+?)]\(([^)#]+)\)(.*)$""")
        val linked = Regex("""\[([^]]+)]\([^)]+\)""")
        var group = ""
        var indent = ""
        index.readText().replace(Regex("""\n {2,}(?=\S)"""), " ").lines().forEach { line ->
            heading.find(line)?.let {
                group = it.groupValues[2]
                val above = if (it.groupValues[1] == "##") "  " else "      "
                menu.append("$above- \"$group\":\n")
                indent = "$above    "
                if (it.groupValues[1] == "##") agentsList.append("\n## $group\n\n")
                if (group == evidence) agentsList.append("\n## Optional\n\n")
            }
            entry.find(line)?.let {
                val (title, link, rest) = it.destructured
                val page = made[link] ?: pages[index.parentFile.resolve(link).normalize()] ?: link.also { problems += "docs/README.md: $link is no page of the site." }
                val sentence = rest.removePrefix(":").trim().replace(linked, "$1")
                val description = sentence.replace(Regex("[`*]"), "").replaceFirstChar(Char::uppercase)
                if (page in descriptions) problems += "docs/README.md: $link starts more than one item."
                if (description.isEmpty() || description in descriptions.values) problems += "docs/README.md: $link needs a sentence of its own after it."
                descriptions[page] = description
                if (group == evidence) pageSettings[page] = "search: { exclude: true }\n"
                menu.append("$indent- \"$title\": $page\n")
                agentsList.append("- [$title](${address(page)}): $sentence\n")
            }
        }
        (made.values + pages.values - descriptions.keys).distinct().forEach { problems += "docs/README.md: no item starts with a link to $it, so the site's menu would miss it." }

        val servers = agentsPage.readText().split("```").filterIndexed { at, _ -> at % 2 == 1 }.flatMap { Regex("""https?://[^\s"]+""").findAll(it).map { match -> match.value } }
        if (servers.toSet() != setOf(server)) problems += "${name(agentsPage)}: the settings name ${servers.toSet()}, and docsServer in gradle/site.gradle.kts is $server."

        services.files.delete { delete(target) }
        val output = target.get().asFile
        fun write(path: String, text: String) = output.resolve(path).apply { parentFile.mkdirs() }.writeText(text)
        pages.forEach { (page, path) ->
            val head = "---\ndescription: \"${descriptions[path].orEmpty().replace("\"", "\\\"")}\"\n${pageSettings[path].orEmpty()}---\n\n"
            write("docs/$path", head + rendered(page, forAgents = false))
            val (title, text) = rendered(page, forAgents = true).split("\n", limit = 2)
            val forAgent = "$title\n\n> Kait $release. All pages: ${url.get()}llms.txt\n$text"
            // checkFirstScreen measures the file in the repository; here the line above comes on top of it.
            page.readText().substringBefore("\n<!-- first-screen:end -->", "").lines().last().takeIf(String::isNotEmpty)?.let { lastRule ->
                val end = forAgent.substringBefore(lastRule).toByteArray().size + lastRule.toByteArray().size
                if (end > 1536) problems += "${name(page)}: in ${markdownPath(path)} the rules end at byte $end, after the first 1536."
            }
            write("markdown/${markdownPath(path)}", forAgent)
        }
        write("docs/llms.txt", rendered(agentsHead, forAgents = true) + agentsList +
            "- [llms-full.txt](${url.get()}llms-full.txt): the API with its rules and examples in one long file\n")
        // The two summaries of the repository in one file: the long one, and the parts of the short one that say more or less the same in other words.
        val inShort = shortSummary.readText().substringAfter("\n## Modules\n").substringBefore("\n## Roadmap status\n")
        write("docs/llms-full.txt", fullSummary.readText().trimEnd() + "\n\n## Modules, API and Ktor routes in short\n$inShort\n")
        if (problems.isNotEmpty()) throw GradleException("Documentation site:\n" + problems.joinToString("\n") { "- $it" })

        write(
            "mkdocs.yml",
            settings.readText() + "\nsite_url: ${url.get()}\nrepo_url: $repository\ncopyright: Kait $release, Apache License 2.0\n" +
                "extra:\n  release: $release\n  changelog: $released/CHANGELOG.md\n$menu",
        )
        write("docs/robots.txt", "User-agent: *\nAllow: /\n\nSitemap: ${url.get()}sitemap.xml\n")
        services.files.copy {
            from(theme) { into("theme") }
            from(docs) {
                exclude("**/*.md")
                into("docs")
            }
            from(services.archives.zipTree(mermaid.singleFile)) {
                include("**/dist/mermaid.min.js", "META-INF/resources/webjars/mermaid/*/LICENSE")
                eachFile { path = "docs/assets/" + if (name == "LICENSE") "mermaid.LICENSE.txt" else name }
                includeEmptyDirs = false
            }
            into(output)
        }
        logger.lifecycle("Documentation site: ${pages.size} pages in ${name(output)}.")
    }
}

tasks.register("site") {
    group = "documentation"
    description = "Builds the documentation site with the API reference into build/site and checks its links. Needs Python 3.11 or newer. Not part of preflight."
    dependsOn("apiDocs", siteTools, siteSources)
    val services = objects.newInstance<SiteServices>()
    val sources = siteSourcesDir
    val tools = siteToolsDir
    val apiReference = layout.buildDirectory.dir("api-docs")
    val served = layout.buildDirectory.dir("site")
    val destination = siteOutput
    val url = siteUrl
    val release = version.toString()
    val repository = repositoryUrl
    val released = releasedFiles
    doLast {
        val work = sources.get().asFile
        val programs = tools.get().asFile.resolve("bin")
        services.exec.exec {
            workingDir(work)
            commandLine(programs.resolve("zensical").path, "build", "--clean", "--strict")
        }
        services.files.delete { delete(served) }
        services.files.copy {
            from(work.resolve("out"))
            from(work.resolve("markdown"))
            from(apiReference) { into("api") }
            into(destination)
        }
        val site = destination.get().asFile
        val api = site.resolve("api")
        // GitHub Pages runs Jekyll, which drops some files, unless this file is there.
        site.resolve(".nojekyll").writeText("")

        // Dokka links a KDoc reference to a member that is not public to a page it does not write; keep the text only.
        val apiLink = Regex("""<a href="([^":#?]+)(?:[#?][^"]*)?">(.*?)</a>""")
        val apiHeader = """<a class="library-name--link""""
        var unlinked = 0
        api.walk().filter { it.isFile && it.extension == "html" }.forEach { page ->
            val text = apiLink.replace(page.readText()) {
                if (page.resolveSibling(it.groupValues[1]).exists()) it.value else it.groupValues[2].also { unlinked++ }
            }
            // Here and not in Dokka's settings, which would change the published javadoc jars as well.
            val home = site.resolve("index.html").relativeTo(page.parentFile).invariantSeparatorsPath
            val wayBack = text.replaceFirst(apiHeader, """<a class="docs--link" href="$home">&larr; Docs</a>$apiHeader""")
            if (wayBack == text && page.name != "navigation.html") {
                throw GradleException("Documentation site: ${page.relativeTo(site)} has no header for the link back to the documentation.")
            }
            page.writeText(wayBack.replace("$repository/blob/main/", "$released/"))
        }
        api.resolve("styles/logo-styles.css").appendText("\n.docs--link { align-self: center; margin-inline: 1rem; color: #fff; white-space: nowrap; text-decoration: none; }\n")

        val homeHeader = site.resolve("index.html").readText().substringAfter("<header").substringBefore("</header>")
        if (release !in homeHeader) throw GradleException("Documentation site: the header does not show $release; site/theme/main.html puts it into the theme's header.")

        val fetched = Regex("""<(?:script|img|iframe|source|video|audio)\b[^>]*\bsrc="?(?:https?:)?//[^>]*>|<link\b(?![^>]*\brel="?canonical)[^>]*\bhref="?(?:https?:)?//[^>]*>""")
        val html = site.walk().filter { it.isFile && it.extension == "html" }.toList()
        val remote = html.flatMap { page -> fetched.findAll(page.readText()).map { "${page.relativeTo(site).invariantSeparatorsPath}: ${it.value}" } }
        if (remote.isNotEmpty()) throw GradleException("Documentation site: pages must not fetch anything from another host:\n" + remote.joinToString("\n") { "- $it" })

        fun checkLinks(arguments: List<String>) = services.exec.exec {
            commandLine(listOf(programs.resolve("lychee").path, "--offline", "--no-progress", "--index-files", "index.html", "--root-dir", served.get().asFile.path) + arguments)
        }
        checkLinks(listOf("--include-fragments") + html.filterNot { it.startsWith(api) }.map { it.path })
        // What coding agents read has full addresses; look for them in the build.
        val forAgents = site.walk().filter { it.isFile && it.name == "index.md" }.map { it.path }.toList() + site.resolve("llms.txt").path
        checkLinks(listOf("--include-fragments", "--remap", "^${url.get().replace(".", "\\.")} file://${site.path}/") + forAgents)
        // Without fragments: Dokka gives some inherited functions a link to an anchor it does not write.
        checkLinks(listOf(api.path))
        logger.lifecycle(
            "Documentation site: ${html.size} pages in ${site.relativeTo(rootDir).invariantSeparatorsPath}, " +
                "$unlinked API links to undocumented members turned into text. site/README.md says how to look at it.",
        )
    }
}
