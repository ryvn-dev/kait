import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.maven.publish) apply false
}

allprojects {
    group = "io.github.ryvn-dev"
    version = "0.1.0-alpha.1"

    repositories {
        mavenCentral()
    }
}

val publishedModules = mapOf(
    ":kait" to "Default Kait dependency: kait-core, kait-middleware, and kait-openai in one artifact. Add kait-ktor for Ktor routes and kait-test for tests.",
    ":kait-core" to "Kotlin-native agent toolkit for JVM backends: createAgent, middleware hooks, typed tools, and structured output.",
    ":kait-middleware" to "Optional production middleware for Kait: guardrails, tool timeouts and output limits, run listeners, and summarization.",
    ":kait-openai" to "OpenAI and OpenAI-compatible model provider for Kait (Chat Completions and Responses API).",
    ":kait-ktor" to "Ktor server plugin that exposes Kait agents as JSON and SSE chat routes.",
    ":kait-test" to "FakeModel and test helpers for testing Kait agents offline.",
)

val buildableModules = subprojects.filter { it.buildFile.exists() }

val preflightRepository = layout.buildDirectory.dir("preflight-repo")

val cleanPreflightRepository = tasks.register<Delete>("cleanPreflightRepository") {
    delete(preflightRepository)
}

configure(subprojects.filter { it.path in publishedModules }) {
    apply(plugin = "com.vanniktech.maven.publish")

    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        configure<KotlinJvmProjectExtension> {
            explicitApi()
            @OptIn(ExperimentalAbiValidation::class)
            abiValidation()
        }
    }

    configure<MavenPublishBaseExtension> {
        publishToMavenCentral()
        if (providers.gradleProperty("signingInMemoryKey").isPresent) {
            signAllPublications()
        }
        pom {
            name.set(project.name)
            description.set(publishedModules.getValue(project.path))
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

    tasks.matching { it.name == "publishAllPublicationsToPreflightRepository" }.configureEach {
        dependsOn(cleanPreflightRepository)
    }
}

apply(from = "gradle/core-budget.gradle.kts")
apply(from = "gradle/reports.gradle.kts")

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
    description = "Builds a separate consumer project against the artifacts in build/preflight-repo and runs a FakeModel agent."
    dir = file("preflight/consumer")
    tasks = listOf("test")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to preflightRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
    )
    dependsOn(publishedModules.keys.map { "$it:publishAllPublicationsToPreflightRepository" })
    mustRunAfter(buildableModules.map { "${it.path}:build" })
}

tasks.register("preflight") {
    group = "verification"
    description = "Runs every release check that needs no credentials: clean build with all tests, core dependency and API budget, kait-middleware dependency budget, ABI dumps of every library module, local publish, and a consumer smoke test."
    dependsOn(buildableModules.map { "${it.path}:clean" })
    dependsOn(buildableModules.map { "${it.path}:build" })
    dependsOn(":kait-core:checkCoreBudget")
    dependsOn(":kait-middleware:checkMiddlewareBudget")
    dependsOn(publishedModules.keys.map { "$it:checkKotlinAbi" })
    dependsOn(preflightConsumer)
}
