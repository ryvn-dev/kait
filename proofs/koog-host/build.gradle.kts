import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

val kaitGroup = "io.github.ryvn-dev"
val preflightRepository = rootProject.layout.buildDirectory.dir("preflight-repo")

repositories {
    exclusiveContent {
        forRepository {
            maven {
                name = "kaitPreflight"
                url = uri(preflightRepository)
            }
        }
        filter { includeGroup(kaitGroup) }
    }
}

dependencies {
    implementation(project(":proofs:koog-host:capability"))
    implementation(project(":proofs:koog-bridge"))
    implementation(project(":kait-api"))
    implementation(libs.koog.agents.core)
    implementation(libs.koog.agents.tools)
    implementation(libs.koog.prompt.executor.model)
    implementation(libs.koog.prompt.executor.clients)
    implementation(libs.koog.prompt.model)
    implementation(libs.koog.prompt.llm)
    implementation(libs.koog.serialization.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.koog.agents.features.event.handler)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The Koog app owns the run: Kait's default runtime (createAgent, the loop, checkpointers) must never be on its classpath.
configurations.configureEach {
    val configuration = name
    incoming.afterResolve {
        val runtimes = resolutionResult.allComponents.mapNotNull { component ->
            when (val id = component.id) {
                is ProjectComponentIdentifier ->
                    id.projectPath.takeIf { it.startsWith(":kait") && it != ":kait-api" }
                is ModuleComponentIdentifier ->
                    "${id.group}:${id.module}".takeIf { id.group == kaitGroup && id.module != "kait-api" }
                else -> null
            }
        }
        if (runtimes.isNotEmpty()) {
            throw GradleException(
                "proofs/koog-host resolved ${runtimes.joinToString()} through $configuration; " +
                    "the Koog app may use project(\":kait-api\") only, so Koog, not a Kait runtime, owns the run.",
            )
        }
    }
}

tasks.test {
    useJUnitPlatform()
}

val printRuntimeClasspath = tasks.register("printRuntimeClasspath") {
    group = "verification"
    description = "Prints every component on this Koog app's resolved runtime classpath: Koog, kait-api, the bridge and the capability, and no Kait runtime."
    val artifacts = configurations.runtimeClasspath.get().incoming.artifacts.resolvedArtifacts
    doLast {
        val components = artifacts.get().map { it.id.componentIdentifier.displayName }.distinct().sorted()
        logger.lifecycle("proofs/koog-host runtime classpath (${components.size} components):")
        components.forEach { logger.lifecycle("  $it") }
    }
}

// What a Koog 1.4.0 app is forced to upgrade by adding the published kait-api: the same app resolved without and with it.
fun factsConfiguration(name: String) = configurations.create(name) {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.EXTERNAL))
        attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 17)
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.jvm)
    }
}

val koogApp = factsConfiguration("koogApp")
val koogAppWithKaitApi = factsConfiguration("koogAppWithKaitApi")
val koogAgentsCore = libs.koog.agents.core.get().let { "${it.module}:${it.versionConstraint.requiredVersion}" }
dependencies {
    koogApp(koogAgentsCore)
    koogAppWithKaitApi(koogAgentsCore)
    koogAppWithKaitApi("$kaitGroup:kait-api:${project.version}")
}

val dependencyFacts = tasks.register("dependencyFacts") {
    group = "verification"
    description = "Resolves ai.koog:agents-core alone and with kait-api from build/preflight-repo, and checks the versions that move against dependency-facts.txt."
    dependsOn(":kait-api:publishAllPublicationsToPreflightRepository")
    val without = koogApp.incoming.resolutionResult.rootComponent
    val with = koogAppWithKaitApi.incoming.resolutionResult.rootComponent
    val thisBuild = configurations.runtimeClasspath.get().incoming.resolutionResult.rootComponent
    val expected = layout.projectDirectory.file("dependency-facts.txt")
    val report = layout.buildDirectory.file("reports/dependency-facts.txt")
    val kaitApi = "$kaitGroup:kait-api:${project.version}"
    inputs.file(expected)
    outputs.file(report)
    doLast {
        fun versions(root: ResolvedComponentResult): Map<String, String> {
            val seen = mutableMapOf<String, String>()
            val pending = ArrayDeque(listOf(root))
            val visited = mutableSetOf<Any>()
            while (pending.isNotEmpty()) {
                val component = pending.removeFirst()
                if (!visited.add(component.id)) continue
                (component.id as? ModuleComponentIdentifier)?.let { seen["${it.group}:${it.module}"] = it.version }
                component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { pending += it.selected }
            }
            return seen
        }
        val before = versions(without.get())
        val after = versions(with.get())
        val app = versions(thisBuild.get())
        val watched = listOf(
            "org.jetbrains.kotlin:kotlin-stdlib",
            "org.jetbrains.kotlinx:kotlinx-coroutines-core",
            "org.jetbrains.kotlinx:kotlinx-serialization-json",
        )
        val moved = (before.keys intersect after.keys).filter { before[it] != after[it] }.sorted()
        val added = (after.keys - before.keys).sorted()
        val lines = buildList {
            add("Koog app: $koogAgentsCore, resolved for a Java 17 runtime without and with $kaitApi from build/preflight-repo.")
            watched.forEach { module ->
                val change = when {
                    before[module] == after[module] -> "unchanged"
                    else -> "forced up by kait-api"
                }
                add("$module ${before[module] ?: "absent"} -> ${after[module] ?: "absent"} ($change)")
            }
            add("Every module whose version moves: ${moved.joinToString { "$it ${before[it]} -> ${after[it]}" }.ifEmpty { "none" }}")
            add("Modules kait-api adds: ${added.joinToString { "$it ${after[it]}" }.ifEmpty { "none" }}")
            add(
                "This proof itself, on project(\":kait-api\") with this build's Kotlin plugin: " +
                    watched.joinToString { "$it ${app[it] ?: "absent"}" },
            )
        }
        val text = lines.joinToString("\n", postfix = "\n")
        report.get().asFile.apply { parentFile.mkdirs() }.writeText(text)
        lines.forEach { logger.lifecycle(it) }
        val stated = expected.asFile.readText()
        if (stated != text) {
            throw GradleException(
                "proofs/koog-host/dependency-facts.txt no longer matches what Gradle resolves. Resolved:\n$text" +
                    "If the change is intended, copy ${report.get().asFile} over proofs/koog-host/dependency-facts.txt and update the README.",
            )
        }
    }
}

tasks.named("check") {
    dependsOn(printRuntimeClasspath, dependencyFacts)
}
