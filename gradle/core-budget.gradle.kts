import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult

val coreDependencyBudget = setOf(
    "org.jetbrains.kotlin:kotlin-stdlib",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core",
    "org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm",
    "org.jetbrains.kotlinx:kotlinx-serialization-core",
    "org.jetbrains.kotlinx:kotlinx-serialization-core-jvm",
    "org.jetbrains.kotlinx:kotlinx-serialization-json",
    "org.jetbrains.kotlinx:kotlinx-serialization-json-jvm",
    "org.jetbrains:annotations",
)

val abiClassHeader = Regex("""^(?:public|protected)\b[^{]*?\bclass\s+(\S+)""")
val abiMember = Regex("""^\s+(?:public|protected)\s+(.*?)\b(fun|field)\s+([^\s(]+)""")

fun topLevelDeclarations(dump: File): List<String> {
    val names = sortedSetOf<String>()
    var facadeName: String? = null
    var facadeMembers = mutableListOf<String>()
    var facadeHasConstructor = false
    fun closeFacade() {
        val name = facadeName ?: return
        if (facadeHasConstructor) names += name else names += facadeMembers
        facadeName = null
    }
    dump.readLines().forEach { line ->
        val header = abiClassHeader.find(line)
        if (header != null) {
            closeFacade()
            val simpleName = header.groupValues[1].substringAfterLast('/')
            when {
                '$' in simpleName -> Unit
                simpleName.endsWith("Kt") && "final class" in line -> {
                    facadeName = simpleName
                    facadeMembers = mutableListOf()
                    facadeHasConstructor = false
                }
                else -> names += simpleName
            }
            return@forEach
        }
        if (facadeName == null) return@forEach
        if (line.startsWith("}")) {
            closeFacade()
            return@forEach
        }
        val member = abiMember.find(line) ?: return@forEach
        val name = member.groupValues[3].substringBefore('-')
        when {
            name == "<init>" -> facadeHasConstructor = true
            "synthetic" in member.groupValues[1] || '$' in name -> Unit
            "static" in member.groupValues[1] -> facadeMembers += name
        }
    }
    closeFacade()
    return names.toList()
}

fun describe(artifact: ResolvedArtifactResult): Pair<String, String> =
    when (val id = artifact.id.componentIdentifier) {
        is ModuleComponentIdentifier -> "${id.group}:${id.module}" to "${id.group}:${id.module}:${id.version}"
        is ProjectComponentIdentifier -> "project ${id.projectPath}" to "project ${id.projectPath}"
        else -> id.displayName to id.displayName
    }

fun Project.declarationBudget(allowed: Set<String>, allowedDescription: String) {
    val moduleName = name
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        val baselineDump = layout.projectDirectory.file("api/$moduleName.api")
        val baselinePath = "$moduleName/api/$moduleName.api"
        val runtimeArtifacts = configurations.named("runtimeClasspath").flatMap { it.incoming.artifacts.resolvedArtifacts }
        val declarationsReport = layout.buildDirectory.file("core-budget/public-declarations.txt")

        val updateCoreBudget = tasks.register("updateCoreBudget") {
            group = "verification"
            description = "Rewrites the committed $moduleName API dump that checkCoreBudget compares against."
            dependsOn("updateKotlinAbi")
        }

        val checkCoreBudget = tasks.register("checkCoreBudget") {
            group = "verification"
            description = "Fails when $moduleName gains a runtime dependency outside its budget or its public top-level surface differs from the committed API dump."
            val currentDump = tasks.named("internalDumpKotlinAbi").map { task ->
                task.outputs.files.asFileTree.matching { include("*.api") }.singleFile
            }
            dependsOn("internalDumpKotlinAbi")
            mustRunAfter(updateCoreBudget)
            inputs.files(tasks.named("internalDumpKotlinAbi")).withPropertyName("currentDump")
            inputs.file(baselineDump).withPropertyName("baselineDump").optional()
            inputs.property("runtimeArtifacts", runtimeArtifacts.map { artifacts -> artifacts.map { describe(it).second }.sorted() })
            inputs.property("budget", allowed.sorted())
            outputs.file(declarationsReport)
            doLast {
                val outside = runtimeArtifacts.get().map(::describe).filter { it.first !in allowed }.map { it.second }.distinct().sorted()
                if (outside.isNotEmpty()) {
                    throw GradleException(
                        buildString {
                            appendLine("$moduleName runtime classpath is over the core dependency budget.")
                            outside.forEach { appendLine("  Not allowed: $it") }
                            appendLine("$moduleName may depend only on $allowedDescription.")
                            append("Move the code that needs these artifacts into a provider or integration module, or record the reason in DESIGN.md (Dependency budget) and extend coreDependencyBudget in gradle/core-budget.gradle.kts.")
                        },
                    )
                }
                val current = topLevelDeclarations(currentDump.get())
                val report = declarationsReport.get().asFile
                report.parentFile.mkdirs()
                report.writeText(current.joinToString("\n", postfix = "\n"))
                val baselineFile = baselineDump.asFile
                if (!baselineFile.isFile) {
                    throw GradleException("$moduleName has no committed API dump at $baselinePath. Run ./gradlew updateCoreBudget (gradlew.bat updateCoreBudget on Windows) and commit $baselinePath.")
                }
                val baseline = topLevelDeclarations(baselineFile)
                val added = current - baseline.toSet()
                val removed = baseline - current.toSet()
                if (added.isNotEmpty() || removed.isNotEmpty()) {
                    throw GradleException(
                        buildString {
                            appendLine("$moduleName public top-level surface differs from the committed API dump (baseline ${baseline.size} declarations, current ${current.size}).")
                            appendLine("  Added: ${added.joinToString().ifEmpty { "none" }}")
                            appendLine("  Removed: ${removed.joinToString().ifEmpty { "none" }}")
                            append("If the change is intended, run ./gradlew updateCoreBudget (gradlew.bat updateCoreBudget on Windows) and commit $baselinePath; otherwise make the new declarations internal.")
                        },
                    )
                }
                logger.lifecycle("$moduleName budget: ${runtimeArtifacts.get().size} runtime artifacts within budget, ${current.size} public top-level declarations match $baselinePath.")
            }
        }

        tasks.matching { it.name == "checkKotlinAbi" }.configureEach { mustRunAfter(checkCoreBudget) }
        tasks.matching { it.name == "check" }.configureEach { dependsOn(checkCoreBudget) }
    }
}

val declarationBudgetModules = listOf(":kait-api", ":kait-core")
extra["declarationBudgetModules"] = declarationBudgetModules

project(":kait-api") {
    declarationBudget(coreDependencyBudget, "the Kotlin stdlib, kotlinx-coroutines-core and kotlinx-serialization (core, json)")
}

// The modules built on kait-api log through the SLF4J API alone; the application picks the binding (DESIGN.md, Dependency budget).
val loggingFacade = "org.slf4j:slf4j-api"

project(":kait-core") {
    declarationBudget(
        coreDependencyBudget + "project :kait-api" + loggingFacade,
        "kait-api, the Kotlin stdlib, kotlinx-coroutines-core, kotlinx-serialization (core, json) and the SLF4J API",
    )
}

val middlewareDependencyBudget = coreDependencyBudget + "project :kait-api" + loggingFacade

fun Project.runtimeDependencyBudget(taskName: String, allowed: Set<String>, rule: String, advice: String) {
    val moduleName = name
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        val runtimeArtifacts = configurations.named("runtimeClasspath").flatMap { it.incoming.artifacts.resolvedArtifacts }

        val check = tasks.register(taskName) {
            group = "verification"
            description = "Checks the runtime classpath: $rule"
            inputs.property("runtimeArtifacts", runtimeArtifacts.map { artifacts -> artifacts.map { describe(it).second }.sorted() })
            inputs.property("budget", allowed.sorted())
            doLast {
                val outside = runtimeArtifacts.get().map(::describe).filter { it.first !in allowed }.map { it.second }.distinct().sorted()
                if (outside.isNotEmpty()) {
                    throw GradleException(
                        buildString {
                            appendLine("$moduleName runtime classpath is over its dependency budget.")
                            outside.forEach { appendLine("  Not allowed: $it") }
                            appendLine(rule)
                            append(advice)
                        },
                    )
                }
                logger.lifecycle("$moduleName budget: ${runtimeArtifacts.get().size} runtime artifacts within budget.")
            }
        }

        tasks.matching { it.name == "check" }.configureEach { dependsOn(check) }
    }
}

project(":kait-middleware") {
    runtimeDependencyBudget(
        "checkMiddlewareBudget",
        middlewareDependencyBudget,
        "kait-middleware may depend only on kait-api, the core dependency budget and the SLF4J API.",
        "Write the middleware against kait-api's public API only, or move the code that needs these artifacts into its own module.",
    )
}

// The JDBC driver is the application's choice, so the published store brings none.
project(":kait-store-jdbc") {
    runtimeDependencyBudget(
        "checkStoreJdbcBudget",
        middlewareDependencyBudget,
        "kait-store-jdbc may depend only on kait-api, the core dependency budget and the SLF4J API; javax.sql comes from the JDK.",
        "Keep JDBC drivers such as org.xerial:sqlite-jdbc and org.postgresql:postgresql in testImplementation; the application adds the one it runs.",
    )
}

// The workbook and CSV readers use the JDK alone; the SQLite driver of the import is compile-only.
project(":kait-tools-sheets") {
    runtimeDependencyBudget(
        "checkToolsSheetsBudget",
        coreDependencyBudget + "project :kait-api",
        "kait-tools-sheets may depend only on kait-api and the core dependency budget; the zip and XML readers come from the JDK.",
        "Keep org.xerial:sqlite-jdbc in compileOnly and testImplementation, and org.apache.poi:poi-ooxml in testImplementation.",
    )
}

// File tools use java.nio.file from the JDK.
project(":kait-tools-files") {
    runtimeDependencyBudget(
        "checkToolsFilesBudget",
        coreDependencyBudget + "project :kait-api",
        "kait-tools-files may depend only on kait-api and the core dependency budget; java.nio.file comes from the JDK.",
        "Use java.nio.file and java.util.regex, or move the code that needs these artifacts into its own module.",
    )
}

// SQL tools use java.sql from the JDK; the driver is compile-only, so the application chooses the one it runs.
project(":kait-tools-sql") {
    runtimeDependencyBudget(
        "checkToolsSqlBudget",
        middlewareDependencyBudget,
        "kait-tools-sql may depend only on kait-api and the core dependency budget; java.sql comes from the JDK.",
        "Keep org.xerial:sqlite-jdbc in compileOnly and testImplementation; the application adds the driver it runs.",
    )
}

// The code tool starts the docker command as a process, so it needs no client library.
project(":kait-tools-code") {
    runtimeDependencyBudget(
        "checkToolsCodeBudget",
        coreDependencyBudget + "project :kait-api",
        "kait-tools-code may depend only on kait-api and the core dependency budget; it reaches Docker through the docker command.",
        "Use ProcessBuilder and the JSON library kait-api brings, or move the code that needs these artifacts into its own module.",
    )
}

// Instrumentation depends on the OpenTelemetry API alone; the SDK, the exporter and their setup are the application's.
project(":kait-otel") {
    runtimeDependencyBudget(
        "checkOpenTelemetryBudget",
        middlewareDependencyBudget + "project :kait-middleware" +
            setOf("api", "context", "common").map { "io.opentelemetry:opentelemetry-$it" },
        "kait-otel may depend only on kait-middleware, its dependency budget and the OpenTelemetry API (api, context, common).",
        "Keep the OpenTelemetry SDK, exporters and autoconfiguration in testImplementation; the application adds the ones it runs.",
    )
}

// Retrieval brings no client, embedding model or parser: an index and what reads the files are the application's.
project(":kait-rag") {
    runtimeDependencyBudget(
        "checkRagBudget",
        coreDependencyBudget + "project :kait-api",
        "kait-rag may depend only on kait-api and the core dependency budget.",
        "Implement PassageSearch over the client in the application or in a module of its own.",
    )
}

// The core artifact of LangChain4j and what it brings, one by one: no store and no provider comes with the module.
project(":kait-rag-langchain4j") {
    runtimeDependencyBudget(
        "checkRagLangChain4jBudget",
        coreDependencyBudget + "project :kait-api" + "project :kait-rag" + "dev.langchain4j:langchain4j-core" +
            setOf("jackson-annotations", "jackson-core", "jackson-databind").map { "com.fasterxml.jackson.core:$it" } +
            "org.slf4j:slf4j-api" + "org.jspecify:jspecify",
        "kait-rag-langchain4j may depend only on kait-rag, its dependency budget and langchain4j-core with Jackson, slf4j-api and jspecify.",
        "Keep embedding stores and model providers in the application, which passes them to LangChain4jDocumentIndex.",
    )
}

// The PDF parser is the module's own; what it brings is listed one by one, so that a new one fails here.
project(":kait-rag-pdf") {
    runtimeDependencyBudget(
        "checkRagPdfBudget",
        coreDependencyBudget + "project :kait-api" + "project :kait-rag" +
            setOf("pdfbox", "pdfbox-io", "fontbox").map { "org.apache.pdfbox:$it" } + "commons-logging:commons-logging",
        "kait-rag-pdf may depend only on kait-rag, its dependency budget and Apache PDFBox with fontbox, pdfbox-io and commons-logging.",
        "Keep image codecs, text recognition and other parsers in the application or in a module of their own.",
    )
}

// Strategies are built from the run scope's steps, so they bring nothing of their own.
project(":kait-strategies") {
    runtimeDependencyBudget(
        "checkStrategiesBudget",
        coreDependencyBudget + "project :kait-api",
        "kait-strategies may depend only on kait-api and the core dependency budget.",
        "Build the strategy from the steps of KaitRunScope; what it needs beyond them belongs in the application.",
    )
}

// Providers, middleware, stores and the test kit are written against kait-api;
// only their tests may run on the default runtime in kait-core.
val apiOnlyModules = rootProject.subprojects
    .filter { it.parent == rootProject && it.name.startsWith("kait-") && it.name !in setOf("kait-api", "kait-core") }
    .map { it.path }
    .filter { it != ":kait-bom" }
    .sorted()
extra["apiOnlyModules"] = apiOnlyModules

fun pathToProject(root: ResolvedComponentResult, target: String): List<String>? {
    val parents = mutableMapOf<ResolvedComponentResult, ResolvedComponentResult?>(root to null)
    val queue = ArrayDeque(listOf(root))
    while (queue.isNotEmpty()) {
        val component = queue.removeFirst()
        if ((component.id as? ProjectComponentIdentifier)?.projectPath == target) {
            return generateSequence(component) { parents[it] }.map { it.id.displayName }.toList().reversed()
        }
        component.dependencies.filterIsInstance<ResolvedDependencyResult>().map { it.selected }.filter { it !in parents }.forEach {
            parents[it] = component
            queue += it
        }
    }
    return null
}

apiOnlyModules.forEach { modulePath ->
    project(modulePath) {
        val moduleName = name
        pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
            val mainGraphs = listOf("compileClasspath", "runtimeClasspath").associateWith { configuration ->
                configurations.named(configuration).flatMap { it.incoming.resolutionResult.rootComponent }
            }

            val checkApiOnly = tasks.register("checkApiOnly") {
                group = "verification"
                description = "Fails when the main code of $moduleName depends on kait-core instead of kait-api."
                doLast {
                    val paths = mainGraphs.mapNotNull { (configuration, graph) ->
                        pathToProject(graph.get(), ":kait-core")?.let { "  $configuration: ${it.joinToString(" -> ")}" }
                    }
                    if (paths.isNotEmpty()) {
                        throw GradleException(
                            buildString {
                                appendLine("$moduleName main code depends on kait-core, the default runtime:")
                                paths.forEach { appendLine(it) }
                                append("Depend on project(\":kait-api\") and keep project(\":kait-core\") in testImplementation only. ")
                                append("If main code needs a runtime type, move that contract into kait-api.")
                            },
                        )
                    }
                    logger.lifecycle("$moduleName main code depends on kait-api only, not kait-core.")
                }
            }

            tasks.matching { it.name == "check" }.configureEach { dependsOn(checkApiOnly) }
        }
    }
}
