plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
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
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)

    testImplementation(project(":kait-test"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The tests read what the module logs through a capturing SLF4J provider; the published module binds none.
kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/kotlin"))
    // RunLeasesContract: what InMemoryExecutionStore and JdbcExecutionStore both do as RunLeases.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-leases-contract/kotlin"))
    // RunRecordsContract: what InMemoryExecutionStore and JdbcExecutionStore both record and read as RunRecords.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-contract/kotlin"))
}
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/resources")) }

// RunRecordsReplayExtension: every run record these tests leave replays.
kotlin.sourceSets.named("test") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/kotlin")) }
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/resources")) }

tasks.test {
    useJUnitPlatform()
    // GuaranteesPageTest and ToolOperationTransitionTest read these pages, and TurnNamesTest the kait-api ABI dump,
    // so a change to either reruns them.
    inputs.dir(rootProject.layout.projectDirectory.dir("docs"))
        .withPropertyName("docs")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(rootProject.layout.projectDirectory.file("kait-api/api/kait-api.api"))
        .withPropertyName("kaitApiDump")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
