import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier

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

dependencies {
    implementation(project(":kait-api"))
    implementation(libs.koog.prompt.executor.model)
    implementation(libs.koog.prompt.executor.clients)
    implementation(libs.koog.prompt.model)
    implementation(libs.koog.prompt.llm)
    implementation(libs.koog.agents.tools)
    implementation(libs.koog.serialization.core)
    implementation(libs.koog.http.client.core)
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// A proof that Kait's ports stand on another framework: kait-api only, never the default runtime, in main or tests.
configurations.configureEach {
    val configuration = name
    incoming.afterResolve {
        val runtimes = resolutionResult.allComponents.mapNotNull { component ->
            when (val id = component.id) {
                is ProjectComponentIdentifier -> id.projectPath.takeIf { it in setOf(":kait", ":kait-core") }
                is ModuleComponentIdentifier ->
                    "${id.group}:${id.module}".takeIf { id.group == "io.github.ryvn-dev" && id.module in setOf("kait", "kait-core") }
                else -> null
            }
        }
        if (runtimes.isNotEmpty()) {
            throw GradleException(
                "proofs/koog-bridge resolved ${runtimes.joinToString()} through $configuration; " +
                    "it may depend on project(\":kait-api\") only, so the bridge proves the ports without the default runtime.",
            )
        }
    }
}

tasks.test {
    useJUnitPlatform()
}
