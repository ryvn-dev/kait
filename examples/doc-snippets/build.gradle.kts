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
    testImplementation(project(":kait"))
    testImplementation(project(":kait-ktor"))
    testImplementation(project(":kait-test"))
    testImplementation(project(":kait-mcp"))
    testImplementation(project(":kait-store-jdbc"))
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
