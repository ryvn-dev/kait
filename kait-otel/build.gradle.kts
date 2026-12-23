plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":kait-middleware"))
    // The API alone: the application picks the SDK and the exporter (checkOpenTelemetryBudget holds this).
    api(libs.opentelemetry.api)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// RunRecordsReplayExtension: every run record these tests leave replays.
kotlin.sourceSets.named("test") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/kotlin")) }
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/resources")) }

tasks.test {
    useJUnitPlatform()
}
