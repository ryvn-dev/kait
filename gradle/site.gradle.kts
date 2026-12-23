// The documentation site, described in site/README.md. Its text is the pages under docs/ and the home page in site/.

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

val repositoryUrl = "https://github.com/ryvn-dev/kait"

/** The repository's files as released: what the site describes, whatever `main` holds by then. */
val releasedFiles = "$repositoryUrl/blob/v$version"

/** Where the site is published. A page under docs/ that links to this address means a page the build makes. */
val publishedSite = "https://ryvn-dev.github.io/kait/"
val siteUrl = providers.gradleProperty("siteUrl").orElse(publishedSite).map { it.trimEnd('/') + "/" }
val sitePython = providers.gradleProperty("sitePython").orElse("python3")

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

val siteSources = tasks.register("siteSources") {
    description = "Writes the site's pages to build/site-sources from site/home.md and docs/, with the menu of docs/README.md and links that leave the site pointing to GitHub."
    val services = objects.newInstance<SiteServices>()
    val root = rootDir
    val docs = file("docs")
    val home = file("site/home.md")
    val index = file("docs/README.md")
    val summaries = files("llms.txt", "llms-full.txt")
    val settings = file("site/mkdocs.yml")
    val theme = file("site/theme")
    val mermaid = files(mermaidJar)
    val url = siteUrl
    val release = version.toString()
    val repository = repositoryUrl
    val released = releasedFiles
    val published = publishedSite
    val target = siteSourcesDir
    inputs.files(home, summaries, settings, mermaid)
    inputs.dir(docs)
    inputs.dir(theme)
    inputs.property("url", url)
    inputs.property("release", release)
    outputs.dir(target)
    doLast {
        val problems = mutableListOf<String>()
        fun name(file: File) = file.relativeTo(root).invariantSeparatorsPath
        val staged = docs.walk().filter { it.isFile }.associateWith { it.relativeTo(docs).invariantSeparatorsPath } +
            mapOf(home to "index.md", index to "documentation.md")
        val pages = staged.filterKeys { it.extension == "md" }
        val made = mapOf(published + "api/" to "api/index.html")

        val scheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
        val link = Regex("""(?<=]\()([^)\s]+)(?=\))""")
        val fence = Regex("^\\s*```")
        val shallow = Regex("^ {2,3}([-*+] |\\d+\\. |```)")

        fun siteLink(page: File, line: Int, destination: String): String {
            if (destination.startsWith(published)) return URI(url.get()).path + destination.removePrefix(published)
            if (destination.startsWith("#") || scheme.containsMatchIn(destination)) return destination
            val file = page.parentFile.resolve(destination.substringBefore('#')).normalize()
            val fragment = destination.substring(destination.substringBefore('#').length)
            staged[file]?.let { return File(it).relativeTo(File(staged.getValue(page)).parentFile ?: File("")).invariantSeparatorsPath + fragment }
            if (!file.exists() || !file.startsWith(root)) problems += "${name(page)}:$line: link to $destination, which does not exist."
            return (if (file.isDirectory) released.replace("/blob/", "/tree/") else released) + "/${name(file)}$fragment"
        }

        // What the site says about each page, by the page's path in it: a sentence, and settings of the theme.
        val descriptions = mutableMapOf(
            "index.md" to "A Kotlin library for building AI agents: how to install it, a first agent, and where to read on.",
            "documentation.md" to "Every page of the Kait documentation, with one sentence each.",
        )
        val pageSettings = mutableMapOf("index.md" to "hide: [navigation, toc]\n", "documentation.md" to "search: { exclude: true }\n")
        val menu = StringBuilder("nav:\n  - \"Home\": index.md\n")
        val heading = Regex("^(##|###) (.+)$")
        val entry = Regex("""^- \[(.+?)]\(([^)#]+)\)(.*)$""")
        val markup = Regex("""\[([^]]+)]\([^)]+\)|[`*]""")
        var group = ""
        var indent = ""
        index.readText().replace(Regex("""\n {2,}(?=\S)"""), " ").lines().forEach { line ->
            heading.find(line)?.let {
                group = it.groupValues[2]
                val above = if (it.groupValues[1] == "##") "  " else "      "
                menu.append("$above- \"$group\":\n")
                indent = "$above    "
            }
            entry.find(line)?.let {
                val (title, link, rest) = it.destructured
                val page = made[link] ?: pages[index.parentFile.resolve(link).normalize()] ?: link.also { problems += "docs/README.md: $link is no page of the site." }
                val description = markup.replace(rest.removePrefix(":").trim()) { mark -> mark.groupValues[1] }.replaceFirstChar(Char::uppercase)
                if (page in descriptions) problems += "docs/README.md: $link starts more than one item."
                if (description.isEmpty() || description in descriptions.values) problems += "docs/README.md: $link needs a sentence of its own after it."
                descriptions[page] = description
                if (group == "Evidence") pageSettings[page] = "search: { exclude: true }\n"
                menu.append("$indent- \"$title\": $page\n")
            }
        }
        (made.values + pages.values - descriptions.keys).forEach { problems += "docs/README.md: no item starts with a link to $it, so the site's menu would miss it." }

        services.files.delete { delete(target) }
        val output = target.get().asFile
        pages.forEach { (page, path) ->
            var fenced = false
            val text = if (page == home) page.readText().replace("@version@", release).replace("@site@", url.get()) else page.readText()
            val lines = text.trimEnd().lines().mapIndexed { at, line ->
                val opens = fence.containsMatchIn(line)
                if (!fenced && shallow.containsMatchIn(line)) {
                    problems += "${name(page)}:${at + 1}: indent what is nested in a list by four spaces; the site does not nest it with fewer."
                }
                if (opens) fenced = !fenced
                if (fenced || opens) line else link.replace(line) { siteLink(page, at + 1, it.value) }
            }
            val head = "---\ndescription: \"${descriptions[path].orEmpty().replace("\"", "\\\"")}\"\n${pageSettings[path].orEmpty()}---\n\n"
            output.resolve("docs/$path").apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n", prefix = head, postfix = "\n"))
        }
        if (problems.isNotEmpty()) throw GradleException("Documentation site:\n" + problems.joinToString("\n") { "- $it" })

        output.resolve("mkdocs.yml").writeText(
            settings.readText() + "\nsite_url: ${url.get()}\nrepo_url: $repository\ncopyright: Kait $release, Apache License 2.0\n" +
                "extra:\n  release: $release\n  changelog: $released/CHANGELOG.md\n$menu",
        )
        output.resolve("docs/robots.txt").writeText("User-agent: *\nAllow: /\n\nSitemap: ${url.get()}sitemap.xml\n")
        services.files.copy {
            from(theme) { into("theme") }
            from(summaries) { into("docs") }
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
        // Without fragments: Dokka gives some inherited functions a link to an anchor it does not write.
        checkLinks(listOf(api.path))
        logger.lifecycle(
            "Documentation site: ${html.size} pages in ${site.relativeTo(rootDir).invariantSeparatorsPath}, " +
                "$unlinked API links to undocumented members turned into text. site/README.md says how to look at it.",
        )
    }
}
