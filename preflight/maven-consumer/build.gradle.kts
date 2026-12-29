import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

layout.buildDirectory.set(file("../../build/preflight-maven-consumer"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew rehearseRelease from the repository root.")
val kaitGroup = "io.github.ryvn-dev"

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation("$kaitGroup:kait:$kaitVersion")
    implementation("$kaitGroup:kait-ktor:$kaitVersion")
    implementation("$kaitGroup:kait-test:$kaitVersion")
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
}

val contract = sourceSets.create("contract")
configurations.named("contractImplementation") { extendsFrom(configurations.implementation.get()) }

dependencies {
    "contractImplementation"(libs.junit.jupiter.api)
    "contractRuntimeOnly"(libs.junit.jupiter.engine)
    "contractRuntimeOnly"(libs.junit.platform.launcher)
}

tasks.register<Test>("contractTest") {
    description = "Runs ExecutionStoreContract against InMemoryExecutionStore, compiled from the published Kait POMs plus the JUnit Jupiter API the store author declares, since kait-test brings no JUnit."
    testClassesDirs = contract.output.classesDirs
    classpath = contract.runtimeClasspath
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
    doLast {
        val results = reports.junitXml.outputLocation.get().asFile.walkTopDown().filter { it.name.endsWith(".xml") }.toList()
        val cases = results.sumOf { Regex("tests=\"(\\d+)\"").find(it.readText())?.groupValues?.get(1)?.toInt() ?: 0 }
        if (cases == 0) throw GradleException("contractTest ran no ExecutionStoreContract cases; JUnit did not discover the inherited @Test methods.")
        logger.lifecycle("ExecutionStoreContract from the published kait-test POM: $cases cases ran against InMemoryExecutionStore.")
    }
}

tasks.jar {
    manifest.attributes("Automatic-Module-Name" to "kait.rehearsal")
}

tasks.register<Exec>("runOnModulePath") {
    description = "Runs the rehearsal app with every jar, Kait and third-party, on the module path and none on the class path."
    val modulePath = files(tasks.jar, configurations.runtimeClasspath)
    inputs.files(modulePath)
    outputs.upToDateWhen { false }
    executable = File(System.getProperty("java.home"), "bin/java").path
    argumentProviders += CommandLineArgumentProvider {
        listOf("--module-path", modulePath.asPath, "--add-modules", "ALL-MODULE-PATH", "-m", "kait.rehearsal/rehearsal.RehearsalKt")
    }
}

fun publishedView(artifact: String, like: String): Configuration =
    configurations.detachedConfiguration(dependencies.create("$kaitGroup:$artifact:$kaitVersion")).also { view ->
        val source = configurations.getByName(like).attributes
        view.attributes {
            source.keySet().forEach { key ->
                @Suppress("UNCHECKED_CAST")
                attribute(key as Attribute<Any>, source.getAttribute(key)!!)
            }
        }
    }

tasks.register("checkPublishedDependencies") {
    description = "Resolves each published Kait artifact from its POM alone and checks what a consumer sees on the compile and runtime classpath."
    doLast {
        val problems = mutableListOf<String>()
        val kaitVariants = sortedSetOf<String>()
        fun modules(artifact: String, like: String): Set<String> {
            val result = publishedView(artifact, like).incoming.resolutionResult
            result.allComponents.filter { (it.id as? ModuleComponentIdentifier)?.group == kaitGroup }.forEach { component ->
                kaitVariants += component.variants.map { it.displayName }
                val fromMetadata = component.variants.map { it.displayName }.filter { it.endsWith("Elements") }
                if (fromMetadata.isNotEmpty()) problems += "$artifact: ${component.id.displayName} resolved from Gradle module metadata ($fromMetadata), not from its POM."
            }
            return result.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
                .map { "${it.group}:${it.module.removeSuffix("-jvm")}" }
                .toSet()
        }
        fun expect(artifact: String, classpath: String, view: Set<String>, present: List<String>, absent: List<String>) {
            present.filter { it !in view }.forEach { problems += "$artifact $classpath classpath is missing $it; it has ${view.sorted()}." }
            absent.filter { it in view }.forEach { problems += "$artifact $classpath classpath must not contain $it." }
        }
        val kaitApiExports = listOf(
            "$kaitGroup:kait-api",
            "org.jetbrains.kotlinx:kotlinx-coroutines-core",
            "org.jetbrains.kotlinx:kotlinx-serialization-json",
            "org.jetbrains.kotlin:kotlin-stdlib",
        )
        val adapters = mapOf(
            "kait-middleware" to emptyList(),
            "kait-openai" to listOf("io.ktor:ktor-client-core"),
            "kait-ktor" to listOf("io.ktor:ktor-server-core"),
            "kait-test" to emptyList(),
            "kait-store-jdbc" to emptyList(),
            "kait-mcp" to listOf("io.modelcontextprotocol:kotlin-sdk"),
            "kait-otel" to listOf("$kaitGroup:kait-middleware", "io.opentelemetry:opentelemetry-api"),
            "kait-rag" to emptyList(),
            "kait-rag-langchain4j" to listOf("$kaitGroup:kait-rag", "dev.langchain4j:langchain4j-core"),
            "kait-rag-pdf" to listOf("$kaitGroup:kait-rag"),
            "kait-strategies" to emptyList(),
            "kait-tools-code" to emptyList(),
            "kait-tools-files" to emptyList(),
            "kait-tools-sheets" to emptyList(),
            "kait-tools-sql" to emptyList(),
        )
        adapters.forEach { (artifact, ownApi) ->
            val compile = modules(artifact, "compileClasspath")
            expect(artifact, "compile", compile, kaitApiExports + ownApi, listOf("$kaitGroup:kait-core", "$kaitGroup:kait"))
            expect(artifact, "runtime", modules(artifact, "runtimeClasspath"), kaitApiExports + ownApi, listOf("$kaitGroup:kait-core"))
        }
        expect("kait-test", "compile", modules("kait-test", "compileClasspath"), emptyList(), listOf("org.junit.jupiter:junit-jupiter-api"))
        expect("kait-test", "runtime", modules("kait-test", "runtimeClasspath"), emptyList(), listOf("org.junit.jupiter:junit-jupiter-api"))
        val jdbcDrivers = listOf("org.xerial:sqlite-jdbc", "org.postgresql:postgresql")
        val leftToTheApplication = mapOf(
            "kait-store-jdbc" to jdbcDrivers,
            "kait-tools-sheets" to jdbcDrivers,
            "kait-tools-sql" to jdbcDrivers,
            "kait-otel" to listOf("io.opentelemetry:opentelemetry-sdk"),
            "kait-rag" to listOf("org.junit.jupiter:junit-jupiter-api"),
            "kait-rag-langchain4j" to listOf("dev.langchain4j:langchain4j"),
            "kait-mcp" to listOf("io.ktor:ktor-client-cio", "io.ktor:ktor-server-cio"),
        )
        leftToTheApplication.forEach { (artifact, absent) ->
            listOf("compile", "runtime").forEach { expect(artifact, it, modules(artifact, "${it}Classpath"), emptyList(), absent) }
        }
        expect("kait-openai", "compile", modules("kait-openai", "compileClasspath"), emptyList(), listOf("io.ktor:ktor-client-cio"))
        expect("kait-openai", "runtime", modules("kait-openai", "runtimeClasspath"), listOf("io.ktor:ktor-client-cio"), emptyList())
        expect("kait-rag-pdf", "compile", modules("kait-rag-pdf", "compileClasspath"), emptyList(), listOf("org.apache.pdfbox:pdfbox"))
        expect("kait-rag-pdf", "runtime", modules("kait-rag-pdf", "runtimeClasspath"), listOf("org.apache.pdfbox:pdfbox"), emptyList())
        expect("kait-api", "compile", modules("kait-api", "compileClasspath"), kaitApiExports - "$kaitGroup:kait-api", listOf("$kaitGroup:kait-core"))
        expect("kait-core", "compile", modules("kait-core", "compileClasspath"), kaitApiExports, emptyList())
        val umbrella = listOf("kait-core", "kait-middleware", "kait-openai").map { "$kaitGroup:$it" }
        expect("kait", "compile", modules("kait", "compileClasspath"), umbrella + kaitApiExports, listOf("$kaitGroup:kait-ktor", "$kaitGroup:kait-test"))
        // What a Maven build gets from importing the BOM in dependencyManagement: the version of an artifact named without one.
        val managed = configurations.detachedConfiguration(
            dependencies.platform("$kaitGroup:kait-bom:$kaitVersion"),
            dependencies.create("$kaitGroup:kait-ktor"),
            dependencies.create("$kaitGroup:kait-tools-sql"),
        ).incoming.resolutionResult
        managed.allDependencies.filterIsInstance<org.gradle.api.artifacts.result.UnresolvedDependencyResult>()
            .forEach { problems += "kait-bom: ${it.requested.displayName} did not resolve with the version of the BOM's POM." }
        if (problems.isNotEmpty()) throw GradleException("Published POMs expose the wrong dependencies:\n" + problems.joinToString("\n"))
        logger.lifecycle("Published POMs (Kait variants $kaitVariants): kait-api and its kotlinx dependencies reach the compile classpath of every adapter; kait-core never does; ${leftToTheApplication.keys.joinToString()} bring no driver, SDK, engine or test library of the application's; and the POM of kait-bom gives kait-ktor and kait-tools-sql their version.")
    }
}
