// META-INF/kait/<artifactId>.api.txt: the public API of each library module as plain text, in its jar and its sources jar.
// The name is the module's, so a jar made of several modules holds each file.
// Generated from the sources by the :correctness-report tool at build time, never committed.

@Suppress("UNCHECKED_CAST")
val publishedPurposes = rootProject.extra["publishedModuleDescriptions"] as Map<String, String>

val unpublishedPurposes = mapOf(
    ":kait-mcp" to "Experimental MCP adapter: imports a server's tools into an agent and exports Kait tools to an MCP server.",
    ":kait-otel" to "Experimental OpenTelemetry listener: one span per run, model call and tool call, without content.",
    ":kait-rag" to "Experimental retrieval: search tools over your documents, scoped by the run's context, with sources and citation checks.",
    ":kait-rag-pdf" to "Experimental PDF import for kait-rag: the text of an untrusted PDF by page, with page numbers as sources.",
    ":kait-tools-sheets" to "Experimental tools over an uploaded workbook or CSV file: the model lists, describes and reads its sheets, and the application imports them into SQLite.",
    ":kait-tools-sql" to "Experimental read-only SQL tools: the model reads a SQLite database and cannot write to it.",
)

val apiTextModules = file("gradle/modules.txt").readLines()
    .map { it.trim() }
    .filter { it.isNotEmpty() && !it.startsWith("#") }
    .map { ":" + it.substringBefore(' ') }
val apiTextTool = "dev.ryvn.kait.correctness.ApiTextKt"

fun Project.apiTextClasspath(): Configuration = configurations.create("apiTextClasspath") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
    dependencies.add(project.dependencies.project(mapOf("path" to ":correctness-report")))
}

/** The library modules the main code of this one brings in, as `kait` does its parts. */
fun Project.bringsIn(): List<String> = configurations.getByName("api").dependencies
    .withType<ProjectDependency>().map { it.path.removePrefix(":") }.sorted()

apiTextModules.forEach { path ->
    project(path) {
        val purpose = publishedPurposes[path] ?: unpublishedPurposes[path]
            ?: throw GradleException("$path has no purpose line for its API text; add one to unpublishedPurposes in gradle/api-text.gradle.kts.")
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            val tool = apiTextClasspath()
            val output = layout.buildDirectory.file("api-text/${project.name}.api.txt")
            val brings = provider { bringsIn().joinToString(",") }
            val generate = tasks.register<JavaExec>("generateApiText") {
                group = "build"
                description = "Writes this module's public API as text to build/api-text/${project.name}.api.txt, which its jar and sources jar hold under META-INF/kait/."
                classpath = tool
                mainClass.set(apiTextTool)
                inputs.files(fileTree("src/main/kotlin") { include("**/*.kt") }).withPropertyName("sources").withPathSensitivity(PathSensitivity.RELATIVE)
                inputs.property("brings", brings)
                outputs.file(output)
                val fixed = listOf("write", rootDir.path, output.get().asFile.path, project.name, project.version.toString(), (path in publishedPurposes).toString(), purpose)
                argumentProviders.add(CommandLineArgumentProvider { fixed + brings.get() })
            }
            tasks.withType<Jar>().matching { it.name == "jar" || it.name == "sourcesJar" }.configureEach {
                from(generate) { into("META-INF/kait") }
            }
        }
    }
}

tasks.register<JavaExec>("checkApiText") {
    group = "verification"
    description = "Checks that the jar of every library module, and the sources jar of every published one, holds a META-INF/kait/<artifactId>.api.txt that is what its sources give now, that its declarations are those of the committed API dump, and that no two modules' jars share a path under META-INF/kait/."
    val tool = apiTextClasspath()
    val request = layout.buildDirectory.file("api-text/modules.txt")
    classpath = tool
    mainClass.set(apiTextTool)
    args("check", rootDir.path, request.get().asFile.path)
    outputs.upToDateWhen { false }
    val published = publishedPurposes.keys
    apiTextModules.forEach { path ->
        dependsOn("$path:jar")
        if (path in published) dependsOn("$path:sourcesJar")
    }
    doFirst {
        val lines = apiTextModules.map { path ->
            val module = project(path)
            val jars = listOf("jar", "sourcesJar").filter { it == "jar" || path in published }
                .joinToString(";") { module.tasks.named<Jar>(it).get().archiveFile.get().asFile.path }
            val purpose = publishedPurposes[path] ?: unpublishedPurposes.getValue(path)
            listOf(module.name, module.version, path in published, purpose, module.bringsIn().joinToString(","), jars).joinToString("|")
        }
        request.get().asFile.apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n", postfix = "\n"))
    }
}
