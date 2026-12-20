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
    api(project(":kait-api"))
}

// A Kait capability is written against kait-api alone: no Koog, no Kait runtime, no other project of this build.
val kotlinGroups = setOf("org.jetbrains.kotlin", "org.jetbrains.kotlinx", "org.jetbrains")
configurations.configureEach {
    val configuration = name
    incoming.afterResolve {
        val strays = resolutionResult.allComponents.mapNotNull { component ->
            when (val id = component.id) {
                is ProjectComponentIdentifier ->
                    id.projectPath.takeIf { it != ":kait-api" && it != ":proofs:koog-host:capability" }
                is ModuleComponentIdentifier -> "${id.group}:${id.module}".takeIf { id.group !in kotlinGroups }
                else -> null
            }
        }
        if (strays.isNotEmpty()) {
            throw GradleException(
                "proofs/koog-host/capability resolved ${strays.joinToString()} through $configuration; " +
                    "a capability may depend on project(\":kait-api\") only, so it runs on any host that implements the ports.",
            )
        }
    }
}
