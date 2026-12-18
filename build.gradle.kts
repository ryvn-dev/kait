import com.vanniktech.maven.publish.MavenPublishBaseExtension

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
    ":kait-core" to "Kotlin-native agent toolkit for JVM backends: createAgent, middleware hooks, typed tools, and structured output.",
    ":kait-openai" to "OpenAI and OpenAI-compatible model provider for Kait (Chat Completions and Responses API).",
    ":kait-ktor" to "Ktor server plugin that exposes Kait agents as JSON and SSE chat routes.",
    ":kait-test" to "FakeModel and test helpers for testing Kait agents offline.",
)

configure(subprojects.filter { it.path in publishedModules }) {
    apply(plugin = "com.vanniktech.maven.publish")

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
}
