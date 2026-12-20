import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.floor.jvm)
    alias(libs.plugins.kotlin.floor.serialization)
    application
}

layout.buildDirectory.set(file("../../build/preflight-kotlin-floor"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew preflight from the repository root.")
val consumerKotlin = libs.versions.kotlin.consumer.floor.get()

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
    implementation("io.github.ryvn-dev:kait:$kaitVersion")
    implementation("io.github.ryvn-dev:kait-test:$kaitVersion")
}

application {
    mainClass.set("floor.QuickstartKt")
}

tasks.named<JavaExec>("run") {
    args(consumerKotlin)
    outputs.upToDateWhen { false }
}
