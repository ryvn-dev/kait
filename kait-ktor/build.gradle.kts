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

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    // KtorErrorTableTest reads docs/ktor-errors.md, so a change to it reruns the test.
    inputs.file(rootProject.layout.projectDirectory.file("docs/ktor-errors.md"))
        .withPropertyName("ktorErrorsPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
