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
    // The only one: Docker is reached through the docker command (checkToolsCodeBudget holds this).
    api(project(":kait-api"))

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    // SheetChartTest runs the data chat of examples/sheet-chat on the fake docker, which only this module's tests have.
    testImplementation(project(":examples:sheet-chat"))
    testImplementation(project(":kait-tools-sheets"))
    testImplementation(project(":kait-store-jdbc"))
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
