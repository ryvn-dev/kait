plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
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

application {
    mainClass.set("dev.ryvn.kait.examples.streaming.OrderAssistantKt")
}

dependencies {
    implementation(project(":kait-core"))
    implementation(project(":kait-ktor"))
    implementation(project(":kait-middleware"))
    implementation(project(":kait-openai"))
    implementation(project(":kait-test"))
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.auth)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
