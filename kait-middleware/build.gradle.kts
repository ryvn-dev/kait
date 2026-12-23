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
    implementation(libs.slf4j.api)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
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
}
