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
    api(libs.ktor.server.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(project(":kait-store-jdbc"))
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.postgresql)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The tests read what the module logs through a capturing SLF4J provider; the published module binds none.
kotlin.sourceSets.named("test") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/kotlin")) }
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/resources")) }

// RunRecordsReplayExtension: every run record these tests leave replays.
kotlin.sourceSets.named("test") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/kotlin")) }
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/resources")) }

tasks.test {
    useJUnitPlatform()
    // KtorErrorTableTest reads docs/ktor-errors.md, so a change to it reruns the test.
    inputs.file(rootProject.layout.projectDirectory.file("docs/ktor-errors.md"))
        .withPropertyName("ktorErrorsPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // The tests whose class name starts with Postgres run only when KAIT_TEST_POSTGRES_URL names a database.
    inputs.property(
        "postgresRaceEnabled",
        providers.environmentVariable("KAIT_TEST_POSTGRES_URL").map { it.isNotBlank() }.orElse(false),
    )
}
