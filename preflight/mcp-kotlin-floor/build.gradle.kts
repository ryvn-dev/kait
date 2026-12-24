import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.mcp.floor.jvm)
    alias(libs.plugins.kotlin.mcp.floor.serialization)
    application
}

layout.buildDirectory.set(file("../../build/preflight-mcp-kotlin-floor"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew preflightMcpKotlinFloor from the repository root.")
// kait-mcp is not published, so its jar comes as a file and what its build names with api(...) is named here.
val kaitMcpJar = providers.gradleProperty("kaitMcpJar").orNull
    ?: error("Pass -PkaitMcpJar=<path of the kait-mcp jar>, or run ./gradlew preflightMcpKotlinFloor from the repository root.")
val consumerKotlin = libs.versions.kotlin.mcp.consumer.floor.get()

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    implementation(files(kaitMcpJar))
    implementation("io.github.ryvn-dev:kait-api:$kaitVersion")
    implementation(libs.mcp.kotlin.sdk)
}

application {
    mainClass.set("floor.McpImportKt")
}

tasks.named<JavaExec>("run") {
    args(consumerKotlin)
    outputs.upToDateWhen { false }
}
