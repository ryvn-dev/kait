import com.vanniktech.maven.publish.DeploymentValidation
import com.vanniktech.maven.publish.JavaPlatform
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.dokka.gradle.DokkaExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.maven.publish) apply false
    alias(libs.plugins.dokka)
}

allprojects {
    group = "io.github.ryvn-dev"
    version = "0.4.0-alpha.1"

    repositories {
        mavenCentral()
    }
}

val publishedModules = mapOf(
    ":kait" to "Default Kait dependency: kait-core, kait-middleware, and kait-openai in one artifact. Add kait-ktor for Ktor routes and kait-test for tests.",
    ":kait-api" to "Kait contracts: agent, model, tool, middleware, store and error types, plus experimental runtime ports. Depend on it to write a provider, middleware, store or runtime.",
    ":kait-core" to "Default Kait runtime: createAgent, the agent loop, retry, call limits, budgets and in-memory stores, and experimental turns that wait for a person's approval and writes kept on record.",
    ":kait-middleware" to "Optional production middleware for Kait: guardrails, tool timeouts and output limits, tool search, run listeners, summarization, and one line in place of old tool results.",
    ":kait-openai" to "OpenAI and OpenAI-compatible model provider for Kait (Chat Completions and Responses API). Sends text, images, PDFs and sound.",
    ":kait-ktor" to "Ktor server plugin that exposes Kait agents as JSON and SSE chat routes, and as experimental routes for stored turns that wait for a person's approval.",
    ":kait-test" to "Test kit for Kait: FakeModel to test an agent offline, and experimental searches that stop an agent, or a service without one, at each stored change and report a write made twice or a caller told something else.",
    ":kait-store-jdbc" to "Experimental JDBC stores for Kait (SQLite, PostgreSQL) over javax.sql.DataSource: conversations, runs, files, and changes to your own tables recorded in the same transaction. The JDBC driver is the application's own dependency.",
    ":kait-mcp" to "Experimental MCP adapter for Kait: imports a server's tools into an agent and exports Kait tools to an MCP server, on the official Kotlin SDK.",
    ":kait-otel" to "Experimental OpenTelemetry listeners for Kait: one span per run, model call and tool call, and metrics of durations, tokens and failures, without content. Brings the OpenTelemetry API and no SDK or exporter.",
    ":kait-rag" to "Experimental retrieval for Kait: search tools over your documents, scoped by the run's context, with sources and citation checks.",
    ":kait-tools-sql" to "Experimental read-only SQL tools for Kait: the model reads a SQLite database and cannot write to it. The JDBC driver is the application's own dependency.",
    ":kait-rag-langchain4j" to "Experimental index for kait-rag in a LangChain4j embedding store: every search has the caller's scope as a metadata filter. The store and the embedding model are the application's own dependencies.",
    ":kait-rag-pdf" to "Experimental PDF import for kait-rag: the text of an untrusted PDF by page, with page numbers as sources.",
    ":kait-strategies" to "Experimental strategies for Kait that keep their position in the execution store: several read-only branches at once, with the answers that were kept stored.",
    ":kait-tools-code" to "Experimental code tool for Kait: the model runs a Python program in a new Linux container without network, through the docker command.",
    ":kait-tools-files" to "Experimental file tools for Kait: the model lists, reads and searches the text files of one folder that the application picks on every call, and writes there only when the application passes a check.",
    ":kait-tools-sheets" to "Experimental tools for Kait over an uploaded workbook or CSV file: the model lists, describes and reads its sheets, and the application imports them into SQLite. The JDBC driver is the application's own dependency.",
)

// The platform has no jar, API dump or API text, so it is no entry of publishedModules.
val platformModule = ":kait-bom"
val publishedArtifacts = publishedModules +
    (platformModule to "Bill of materials for Kait: every published Kait artifact at one version. Names no third-party artifact.")

fun automaticModuleName(artifact: String): String =
    if (artifact == "kait") "dev.ryvn.kait" else "dev.ryvn.kait." + artifact.removePrefix("kait-").replace('-', '.')

val documentedModules = publishedModules.keys - ":kait"
val publishedKotlinLanguage = KotlinVersion.KOTLIN_2_2
val publishedKotlinStdlib = "2.2.0"
val dokkaExperimentalMarker = ":dokka-experimental"

val buildableModules = subprojects.filter { it.buildFile.exists() && it.path != dokkaExperimentalMarker }

val preflightRepository = layout.buildDirectory.dir("preflight-repo")

val cleanPreflightRepository = tasks.register<Delete>("cleanPreflightRepository") {
    delete(preflightRepository)
}

// Signing material comes only from -P or ORG_GRADLE_PROJECT_ variables at run time.
val signingConfigured = !providers.gradleProperty("signingInMemoryKey").orNull.isNullOrBlank()
val runTimeOnlyProperties = listOf(
    "signingInMemoryKey",
    "signingInMemoryKeyPassword",
    "signingInMemoryKeyId",
    "mavenCentralUsername",
    "mavenCentralPassword",
)

gradle.taskGraph.whenReady {
    val storedInRepository = file("gradle.properties").takeIf { it.isFile }
        ?.let { file -> java.util.Properties().apply { file.reader().use { load(it) } } }
        ?.stringPropertyNames()
        ?.filter { it in runTimeOnlyProperties }
        .orEmpty()
    if (storedInRepository.isNotEmpty()) {
        throw GradleException(
            "gradle.properties in the repository sets ${storedInRepository.sorted().joinToString()}. " +
                "Remove it and pass credentials at run time as ORG_GRADLE_PROJECT_<name> variables (RELEASING.md).",
        )
    }
    val remotePublishes = allTasks.filterIsInstance<PublishToMavenRepository>()
        .filter { it.repository.name != "preflight" }
    if (remotePublishes.isNotEmpty() && !signingConfigured) {
        val repositories = remotePublishes.map { it.repository.name }.distinct().sorted().joinToString()
        throw GradleException(
            "Publishing to $repositories needs a signing key, and none is set. " +
                "Set ORG_GRADLE_PROJECT_signingInMemoryKey (and ORG_GRADLE_PROJECT_signingInMemoryKeyPassword) " +
                "in the publishing shell, see RELEASING.md step 5. " +
                "Unsigned publishing is only allowed to build/preflight-repo (publishAllPublicationsToPreflightRepository).",
        )
    }
}

// The base plugin takes no Maven Central, signing or POM settings from Gradle properties; they are all set here.
configure(subprojects.filter { it.path in publishedArtifacts }) {
    apply(plugin = "com.vanniktech.maven.publish.base")

    pluginManager.withPlugin("java-platform") {
        configure<MavenPublishBaseExtension> { configure(JavaPlatform()) }
    }

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        configure<KotlinJvmProjectExtension> {
            explicitApi()
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation()
            coreLibrariesVersion = publishedKotlinStdlib
        }
        // Published code, test fixtures included, is compiled for the lowest language and API version Kotlin 2.5 accepts
        // (docs/compatibility.md).
        tasks.withType<KotlinCompile>().matching { it.name == "compileKotlin" || it.name == "compileTestFixturesKotlin" }.configureEach {
            compilerOptions {
                languageVersion.set(publishedKotlinLanguage)
                apiVersion.set(publishedKotlinLanguage)
                freeCompilerArgs.add("-Xsuppress-version-warnings")
            }
        }
        tasks.named<Jar>("jar") {
            manifest.attributes(
                "Automatic-Module-Name" to automaticModuleName(project.name),
                "Implementation-Version" to project.version,
            )
        }
        if (path in documentedModules) {
            apply(plugin = "org.jetbrains.dokka")
            dependencies { "dokkaPlugin"(project(dokkaExperimentalMarker)) }
            configure<DokkaExtension> {
                dokkaSourceSets.configureEach {
                    sourceLink {
                        localDirectory.set(file("src/main/kotlin"))
                        remoteUrl("https://github.com/ryvn-dev/kait/blob/main/${project.name}/src/main/kotlin")
                    }
                }
            }
        }
        // The javadoc jar holds this module's Dokka HTML; kait has no code, so its javadoc jar is empty.
        val javadocJar = if (path in documentedModules) JavadocJar.Dokka("dokkaGeneratePublicationHtml") else JavadocJar.Empty()
        configure<MavenPublishBaseExtension> {
            configure(KotlinJvm(javadocJar = javadocJar, sourcesJar = SourcesJar.Sources()))
        }
    }

    configure<MavenPublishBaseExtension> {
        // Upload only: the owner presses Publish in the Central Portal (RELEASING.md step 9).
        publishToMavenCentral(automaticRelease = false, validateDeployment = DeploymentValidation.VALIDATED)
        if (signingConfigured) {
            signAllPublications()
        }
        pom {
            name.set(project.name)
            description.set(publishedArtifacts.getValue(project.path))
            inceptionYear.set("2026")
            url.set("https://github.com/ryvn-dev/kait")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    distribution.set("repo")
                }
            }
            developers {
                developer {
                    id.set("ryvn-dev")
                    name.set("ryvn-dev")
                    url.set("https://github.com/ryvn-dev")
                    email.set("37497872+ryvn-dev@users.noreply.github.com")
                    organization.set("ryvn-dev")
                    organizationUrl.set("https://github.com/ryvn-dev")
                }
            }
            scm {
                url.set("https://github.com/ryvn-dev/kait")
                connection.set("scm:git:https://github.com/ryvn-dev/kait.git")
                developerConnection.set("scm:git:ssh://git@github.com/ryvn-dev/kait.git")
            }
        }
    }

    configure<PublishingExtension> {
        repositories {
            maven {
                name = "preflight"
                url = uri(preflightRepository)
            }
        }
    }

    tasks.matching { it.name.endsWith("ToPreflightRepository") }.configureEach {
        dependsOn(cleanPreflightRepository)
    }
    tasks.matching {
        it.name == "publishToMavenCentral" || it.name == "publishAndReleaseToMavenCentral" ||
            it.name.endsWith("ToMavenCentralRepository")
    }.configureEach {
        dependsOn(":releaseGuard", ":checkPostgresRecord")
    }
}

dokka {
    moduleName.set("Kait")
    dokkaPublications.named("html") {
        outputDirectory.set(layout.buildDirectory.dir("api-docs"))
    }
}

dependencies {
    documentedModules.forEach { dokka(project(it)) }
    dokkaPlugin(project(dokkaExperimentalMarker))
}

tasks.register("apiDocs") {
    group = "documentation"
    description = "Writes the API reference for the published modules to build/api-docs (Dokka HTML). Not part of preflight."
    val site = layout.buildDirectory.dir("api-docs")
    dependsOn("dokkaGeneratePublicationHtml")
    doLast {
        val root = site.get().asFile
        val pages = root.walkTopDown().filter { it.isFile && it.extension == "html" }.toList()
        val marker = "builtin\">ExperimentalKaitApi</span></a>"
        val marked = pages.filter { marker in it.readText() }
        val probe = root.resolve("kait-api/dev.ryvn.kait/-kait-run/attributes.html")
        if (probe !in marked) {
            throw GradleException("API reference does not show @ExperimentalKaitApi on ${probe.relativeTo(rootDir).invariantSeparatorsPath}; check that gradle/dokka-experimental is on the dokkaPlugin classpath.")
        }
        logger.lifecycle("API reference: ${pages.size} pages in build/api-docs, ${marked.size} show @ExperimentalKaitApi. Open build/api-docs/index.html.")
    }
}

apply(from = "gradle/core-budget.gradle.kts")
apply(from = "gradle/reports.gradle.kts")
extra["publishedModulePaths"] = publishedModules.keys.toList()
extra["publishedArtifactPaths"] = publishedArtifacts.keys.toList()
extra["platformModulePath"] = platformModule
apply(from = "gradle/docs-checks.gradle.kts")
apply(from = "gradle/data-classes.gradle.kts")
apply(from = "gradle/site.gradle.kts")

val preflightRequested = gradle.startParameter.taskNames.any { it == "preflight" || it.endsWith(":preflight") }

subprojects {
    pluginManager.withPlugin("base") {
        tasks.configureEach {
            if (name != "clean") mustRunAfter("clean")
        }
    }
    if (preflightRequested) {
        tasks.withType<Test>().configureEach {
            outputs.cacheIf { false }
            outputs.upToDateWhen { false }
        }
    }
}

val preflightConsumer = tasks.register<GradleBuild>("preflightConsumer") {
    group = "verification"
    description = "Builds a separate consumer project against the artifacts in build/preflight-repo, runs a FakeModel agent, and checks that every consumer test ran and passed."
    dir = file("preflight/consumer")
    tasks = listOf("test")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to preflightRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
    )
    dependsOn(publishedModules.keys.map { "$it:publishAllPublicationsToPreflightRepository" })
    mustRunAfter(buildableModules.map { "${it.path}:build" })
    val sources = file("preflight/consumer/src/test/kotlin")
    val results = layout.buildDirectory.dir("preflight-consumer/test-results/test")
    doLast {
        val testAnnotation = Regex("""^\s*@Test\b""")
        val declared = sources.walk().filter { it.isFile && it.extension == "kt" }
            .sumOf { source -> source.readLines().count { testAnnotation.containsMatchIn(it) } }
        val suites = results.get().asFile.listFiles { file -> file.name.startsWith("TEST-") && file.name.endsWith(".xml") }.orEmpty()
        fun count(attribute: String): Int = suites.sumOf { suite ->
            Regex("""<testsuite [^>]*\b$attribute="(\d+)"""").find(suite.readText())?.groupValues?.get(1)?.toInt() ?: 0
        }
        val (tests, failures, errors, skipped) = listOf("tests", "failures", "errors", "skipped").map(::count)
        if (tests != declared || failures + errors + skipped != 0) {
            throw GradleException(
                "External consumer: ${suites.size} result files in ${results.get().asFile} report $tests tests, " +
                    "$failures failures, $errors errors and $skipped skipped, but preflight/consumer declares $declared " +
                    "@Test functions. Every declared test must run and pass; delete stale results and run again.",
            )
        }
        logger.lifecycle("External consumer: $tests tests, 0 failures, 0 skipped.")
    }
}

val preflightApiConsumer = tasks.register<GradleBuild>("preflightApiConsumer") {
    group = "verification"
    description = "Builds a toy AgentRuntime against the published kait-api and kait-test alone and runs a capability through ModelPort and ToolPort."
    dir = file("preflight/api-consumer")
    tasks = listOf("test")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to preflightRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
    )
    dependsOn(publishedModules.keys.map { "$it:publishAllPublicationsToPreflightRepository" })
    mustRunAfter(buildableModules.map { "${it.path}:build" })
}

val consumerKotlinFloor = libs.versions.kotlin.consumer.floor.get()

val preflightKotlinFloor = tasks.register<GradleBuild>("preflightKotlinFloor") {
    group = "verification"
    description = "Compiles and runs the quickstart (kait + kait-test, a typed tool, structured output) with the oldest supported consumer Kotlin, kotlin-consumer-floor in gradle/libs.versions.toml, against build/preflight-repo."
    dir = file("preflight/kotlin-floor")
    tasks = listOf("run")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to preflightRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
    )
    dependsOn(publishedModules.keys.map { "$it:publishAllPublicationsToPreflightRepository" })
    mustRunAfter(buildableModules.map { "${it.path}:build" })
}

val mcpConsumerKotlinFloor = libs.versions.kotlin.mcp.consumer.floor.get()

// kait-mcp is not published: its consumer gets the jar of this build and names the MCP SDK itself.
val preflightMcpKotlinFloor = tasks.register<GradleBuild>("preflightMcpKotlinFloor") {
    group = "verification"
    description = "Compiles and runs one mcpTools import against the kait-mcp jar and the MCP Kotlin SDK of this build with the oldest consumer Kotlin kait-mcp supports, kotlin-mcp-consumer-floor in gradle/libs.versions.toml, so that an SDK that needs a newer compiler fails here."
    dir = file("preflight/mcp-kotlin-floor")
    tasks = listOf("run")
    val jar = project(":kait-mcp").tasks.named<Jar>("jar")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to preflightRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
        "kaitMcpJar" to jar.get().archiveFile.get().asFile.absolutePath,
    )
    dependsOn(jar)
    dependsOn(":kait-api:publishAllPublicationsToPreflightRepository")
    mustRunAfter(buildableModules.map { "${it.path}:build" })
}

tasks.register("checkKotlinFloor") {
    group = "verification"
    description = "Checks that docs/compatibility.md, README.md, llms.txt and llms-full.txt state the consumer Kotlin floor that preflight/kotlin-floor compiles with (kotlin-consumer-floor in gradle/libs.versions.toml), and that docs/compatibility.md states the floor of kait-mcp that preflight/mcp-kotlin-floor compiles with (kotlin-mcp-consumer-floor)."
    val floor = consumerKotlinFloor
    val mcpFloor = mcpConsumerKotlinFloor
    val pages = mapOf(
        "docs/compatibility.md" to file("docs/compatibility.md"),
        "README.md" to file("README.md"),
        "llms.txt" to file("llms.txt"),
        "llms-full.txt" to file("llms-full.txt"),
    )
    inputs.files(pages.values)
    inputs.property("floor", floor)
    inputs.property("mcpFloor", mcpFloor)
    doLast {
        val statement = Regex("""Oldest consumer Kotlin tested: (\S+?)\.?(\s|$)""")
        val problems = pages.mapNotNull { (name, page) ->
            val stated = statement.findAll(page.readText()).map { it.groupValues[1] }.toSet()
            when {
                stated.isEmpty() -> "$name has no line \"Oldest consumer Kotlin tested: $floor\"."
                stated != setOf(floor) -> "$name states the consumer Kotlin floor as ${stated.sorted().joinToString()}, but preflight/kotlin-floor compiles with $floor (kotlin-consumer-floor in gradle/libs.versions.toml). Change the page or the catalog so they agree."
                else -> null
            }
        }
        val mcpStatement = Regex("""Oldest consumer Kotlin tested with `kait-mcp`: (\S+?)\.?(\s|$)""")
        val mcpStated = mcpStatement.findAll(pages.getValue("docs/compatibility.md").readText()).map { it.groupValues[1] }.toSet()
        val mcpProblem = when {
            mcpStated.isEmpty() -> "docs/compatibility.md has no line \"Oldest consumer Kotlin tested with `kait-mcp`: $mcpFloor\"."
            mcpStated != setOf(mcpFloor) -> "docs/compatibility.md states the consumer Kotlin floor of kait-mcp as ${mcpStated.sorted().joinToString()}, but preflight/mcp-kotlin-floor compiles with $mcpFloor (kotlin-mcp-consumer-floor in gradle/libs.versions.toml). Change the page or the catalog so they agree."
            else -> null
        }
        val all = problems + listOfNotNull(mcpProblem)
        if (all.isNotEmpty()) throw GradleException(all.joinToString("\n"))
        logger.lifecycle("Consumer Kotlin floor: ${pages.keys.joinToString()} state $floor, the version preflight/kotlin-floor compiles with.")
        logger.lifecycle("Consumer Kotlin floor of kait-mcp: docs/compatibility.md states $mcpFloor, the version preflight/mcp-kotlin-floor compiles with.")
    }
}

val preflightModulePath = tasks.register("preflightModulePath") {
    group = "verification"
    description = "Checks the Automatic-Module-Name of every jar in build/preflight-repo and compiles a module-info.java that requires them all, so two published artifacts can never share a package."
    val repository = preflightRepository
    val expectedNames = publishedModules.keys.map { it.removePrefix(":") }.associateWith { automaticModuleName(it) }
    val artifactVersion = project.version.toString()
    val workDirectory = layout.buildDirectory.dir("preflight-module-path")
    dependsOn(publishedModules.keys.map { "$it:publishAllPublicationsToPreflightRepository" })
    mustRunAfter(buildableModules.map { "${it.path}:build" })
    outputs.upToDateWhen { false }
    doLast {
        val jars = expectedNames.keys.associateWith { artifact ->
            repository.get().file("io/github/ryvn-dev/$artifact/$artifactVersion/$artifact-$artifactVersion.jar").asFile.also {
                if (!it.isFile) throw GradleException("Published jar ${it.path} is missing; publishAllPublicationsToPreflightRepository should have written it.")
            }
        }
        val wrongNames = jars.mapNotNull { (artifact, jar) ->
            val declared = java.util.jar.JarFile(jar).use { it.manifest?.mainAttributes?.getValue("Automatic-Module-Name") }
            val resolved = java.lang.module.ModuleFinder.of(jar.toPath()).findAll().single().descriptor().name()
            val expected = expectedNames.getValue(artifact)
            if (declared == expected && resolved == expected) null
            else "$artifact: manifest Automatic-Module-Name is ${declared ?: "missing"}, the module system reads $resolved, expected $expected"
        }
        if (wrongNames.isNotEmpty()) {
            throw GradleException(
                "Published jars do not carry their pinned module names (set in build.gradle.kts, automaticModuleName):\n" +
                    wrongNames.joinToString("\n"),
            )
        }
        val modules = expectedNames.values.sorted()
        val work = workDirectory.get().asFile
        work.deleteRecursively()
        val source = work.resolve("src/module-info.java")
        source.parentFile.mkdirs()
        source.writeText(
            "module kait.preflight.modulepath {\n" +
                modules.joinToString("") { "    requires $it;\n" } +
                "}\n",
        )
        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler()
            ?: throw GradleException("preflightModulePath needs a JDK with javac; Gradle is running on ${System.getProperty("java.home")}.")
        val output = java.io.ByteArrayOutputStream()
        val exit = compiler.run(
            null, output, output,
            "-d", work.resolve("classes").path,
            "--module-path", jars.values.joinToString(File.pathSeparator) { it.path },
            source.path,
        )
        val diagnostics = output.toString(Charsets.UTF_8)
        if (exit != 0) {
            val hint = if ("reads package" in diagnostics) {
                "Two published artifacts contain the same package, which the Java module system rejects. " +
                    "Move the classes into a package only their own module uses. "
            } else {
                ""
            }
            throw GradleException("${hint}javac --module-path failed for $modules:\n$diagnostics")
        }
        logger.lifecycle("Module path: ${modules.joinToString()} carry their pinned names and resolve with no shared package.")
    }
}

val releaseGuardClasspath = configurations.create("releaseGuardClasspath") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}
dependencies { releaseGuardClasspath(project(":release-guard")) }

tasks.register<JavaExec>("releaseGuard") {
    group = "publishing"
    description = "Refuses a release from a dirty tree, from a HEAD that is not origin/main, or with a version not newer than the latest v* tag; prints the tag command last. Fetches origin; uploads nothing."
    classpath = releaseGuardClasspath
    mainClass.set("dev.ryvn.kait.release.ReleaseGuardKt")
    args(version.toString())
    workingDir = rootDir
    outputs.upToDateWhen { false }
}

val correctnessReportClasspath = configurations.create("correctnessReportClasspath") {
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
    }
}
dependencies { correctnessReportClasspath(project(":correctness-report")) }

tasks.register<JavaExec>("correctnessReport") {
    group = "verification"
    description = "Writes build/reports/correctness.md from the model-checking evidence that verification/suites.json names; fails, after writing a report that lists the problems, if an evidence file is missing, incomplete, failing or older than its model. Runs no model checker."
    classpath = correctnessReportClasspath
    mainClass.set("dev.ryvn.kait.correctness.CorrectnessReportKt")
    val output = layout.buildDirectory.file("reports/correctness.md")
    args(rootDir.path, output.get().asFile.path)
    workingDir = rootDir
    inputs.file("verification/suites.json").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("verification/evidence").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir("verification/tla").withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(output)
}

/** The published modules with tests on the database of KAIT_TEST_POSTGRES_URL, each in a class whose name starts with Postgres. */
val postgresModules = listOf(":kait-store-jdbc", ":kait-strategies", ":kait-ktor")

val postgresSuiteStarted = layout.buildDirectory.file("postgres-suite/started.txt")

fun JavaExec.postgresRecord(vararg arguments: String) {
    classpath = releaseGuardClasspath
    mainClass.set("dev.ryvn.kait.release.PostgresRecordKt")
    args(*arguments)
    workingDir = rootDir
    outputs.upToDateWhen { false }
}

/** requirePostgresSuite fails when it cannot write the record; in preflight, a run without a database only says so. */
fun recordMode(): String = if (gradle.taskGraph.hasTask(":requirePostgresSuite")) "strict" else "lenient"

/** What the command line leaves out, so that a narrowed run is not recorded as the whole suite. */
fun leftOut(): List<String> = gradle.startParameter.excludedTaskNames.map { "-x $it" } +
    listOf("--tests").filter { option -> gradle.startParameter.taskRequests.any { request -> request.args.any { it.substringBefore('=') == option } } }

val startPostgresRecord = tasks.register<JavaExec>("startPostgresRecord") {
    description = "Notes the commit that the PostgreSQL tests are about to run on; before requirePostgresSuite it stops a run without a database, on a dirty tree, or with tests left out."
    postgresRecord("start", postgresSuiteStarted.get().asFile.path)
    doFirst { args(listOf(recordMode()) + leftOut()) }
}
postgresModules.forEach { project(it).tasks.configureEach { mustRunAfter(startPostgresRecord) } }

val recordPostgresSuite = tasks.register<JavaExec>("recordPostgresSuite") {
    description = "Writes release-records/<commit>.properties when the PostgreSQL tests of kait-store-jdbc, kait-strategies and kait-ktor ran with none skipped on a clean commit."
    dependsOn(startPostgresRecord)
    dependsOn(postgresModules.map { "$it:test" })
    postgresRecord("record", postgresSuiteStarted.get().asFile.path)
    val results = postgresModules.map { "${it.removePrefix(":")}=${project(it).layout.buildDirectory.dir("test-results/test").get().asFile.path}" }
    doFirst { args(listOf(recordMode()) + results) }
}

tasks.register("requirePostgresSuite") {
    group = "publishing"
    description = "Runs the tests of kait-store-jdbc, kait-strategies and kait-ktor on the database of KAIT_TEST_POSTGRES_URL and writes the record that an upload of this commit needs; fails when a PostgreSQL test was skipped or the tree is dirty. Run once for a commit, not by the upload."
    dependsOn(recordPostgresSuite)
}

tasks.register<JavaExec>("checkPostgresRecord") {
    group = "publishing"
    description = "Refuses an upload unless release-records has a record of a full PostgreSQL run on exactly the commit at HEAD, with a clean tree; every Central upload task runs it first. Runs no test."
    postgresRecord("check", *postgresModules.map { it.removePrefix(":") }.toTypedArray())
}

extra["publishedModuleDescriptions"] = publishedModules
extra["platformDescription"] = publishedArtifacts.getValue(platformModule)
extra["automaticModuleNames"] = publishedModules.keys.map { it.removePrefix(":") }.associateWith { automaticModuleName(it) }
extra["buildTaskPaths"] = buildableModules.map { "${it.path}:build" }
apply(from = "gradle/release-rehearsal.gradle.kts")
apply(from = "gradle/api-text.gradle.kts")

tasks.register("preflight") {
    group = "verification"
    description = "Runs every release check that needs no credentials: clean build with all tests, core dependency and API budget, kait-middleware and kait-store-jdbc dependency budgets, main code of providers, middleware, stores and the test kit on kait-api only, ABI dumps of every library module, public data classes against gradle/data-classes.txt, documentation snippets against compiled sources, the API text inside every library jar against its sources and API dump, at a path no other module's jar has (checkApiText), the module manifest, the consumer Kotlin floor stated in the docs, the version of the npm package of the docs server (checkDocsServerVersion), the guarantees page against the test results (checkGuarantees), the threat model, the module graph, the wording and the first screen of the docs and their list of disabled tests (checkThreatModel, checkArchitecture, checkOverclaims, checkFirstScreen, checkDisabledTests), the texts that a model or the reader of a test report acts on against gradle/told-sentences.txt (checkToldSentences), the correctness report of the committed model-checking evidence (correctnessReport), the scorecard and the reliability table of the test results, which fails on a reliability test class that gradle/reliability-scenarios.txt does not map (scorecard, reliabilityTable), and the release rehearsal (rehearseRelease): local publish, artifact and POM checks, pinned module names, a consumer smoke test, the quickstart compiled with the oldest supported consumer Kotlin, one kait-mcp import compiled with the oldest consumer Kotlin kait-mcp supports, a toy runtime built on kait-api alone, a consumer that takes every Kait version from kait-bom, and a Maven-style consumer on the class path and the module path."
    dependsOn(buildableModules.map { "${it.path}:clean" })
    dependsOn(buildableModules.map { "${it.path}:build" })
    dependsOn(":kait-api:checkCoreBudget")
    dependsOn(":kait-core:checkCoreBudget")
    dependsOn(":kait-middleware:checkMiddlewareBudget")
    dependsOn(":kait-store-jdbc:checkStoreJdbcBudget")
    dependsOn((rootProject.extra["apiOnlyModules"] as List<*>).map { "$it:checkApiOnly" })
    dependsOn(publishedModules.keys.map { "$it:checkKotlinAbi" })
    dependsOn("checkDataClasses")
    dependsOn("checkDocSnippets")
    dependsOn("checkApiText")
    dependsOn("checkModuleManifest")
    dependsOn("checkKotlinFloor")
    dependsOn("checkDocsServerVersion")
    dependsOn("correctnessReport")
    dependsOn("rehearseRelease")
    // The report tasks run inside preflight, after the tests they read, so a test class that gradle/reliability-scenarios.txt
    // does not map fails preflight; the PostgreSQL line below stays the last thing it prints.
    dependsOn("scorecard", "reliabilityTable")
    dependsOn(recordPostgresSuite)
    val postgresResults = postgresModules.map { it.removePrefix(":") to project(it).layout.buildDirectory.dir("test-results/test") }
    val dockerResults = listOf(":kait-tools-code", ":examples:code-chart", ":examples:sheet-chat").map { project(it).layout.buildDirectory.dir("test-results/test") }
    doLast {
        val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }
        val suites = postgresResults.associate { (module, directory) ->
            module to directory.get().asFile
                .listFiles { file -> file.name.startsWith("TEST-") && ".Postgres" in file.name && file.name.endsWith(".xml") }
                .orEmpty()
                .map { factory.newDocumentBuilder().parse(it).documentElement }
        }
        val modules = suites.keys.joinToString()
        val without = suites.filterValues { module -> module.sumOf { it.getAttribute("tests").toInt() } == 0 }.keys
        val tests = suites.values.flatten().sumOf { it.getAttribute("tests").toInt() }
        val skipped = suites.values.flatten().sumOf { it.getAttribute("skipped").toInt() }
        val line = when {
            without.isNotEmpty() -> "PostgreSQL: no PostgreSQL test results of ${without.joinToString()} found; " +
                "requirePostgresSuite is required before a release (RELEASING.md step 7)."
            skipped == 0 -> "PostgreSQL: 0 of $tests PostgreSQL tests skipped ($modules); " +
                "recordPostgresSuite says above whether it wrote the record that an upload needs (RELEASING.md step 7)."
            else -> "PostgreSQL: $skipped of $tests PostgreSQL tests SKIPPED ($modules; KAIT_TEST_POSTGRES_URL not set), " +
                "so this preflight says nothing about the PostgreSQL store; requirePostgresSuite is required before a release (RELEASING.md step 7)."
        }
        logger.lifecycle(line)
        val docker = dockerResults.flatMap { directory ->
            directory.get().asFile.listFiles { file -> file.name.startsWith("TEST-") && ".Docker" in file.name && file.name.endsWith(".xml") }
                .orEmpty().map { factory.newDocumentBuilder().parse(it).documentElement }
        }
        val dockerTests = docker.sumOf { it.getAttribute("tests").toInt() }
        val dockerSkipped = docker.sumOf { it.getAttribute("skipped").toInt() }
        logger.lifecycle(
            when {
                dockerTests == 0 -> "Docker: no kait-tools-code Docker test results found."
                dockerSkipped == 0 -> "Docker: 0 of $dockerTests kait-tools-code Docker tests skipped."
                else -> "Docker: $dockerSkipped of $dockerTests kait-tools-code Docker tests SKIPPED (no Docker daemon that can start a " +
                    "container), so this preflight says nothing about what a container does; kait-tools-code/docker-tests.sh runs them."
            },
        )
    }
}
