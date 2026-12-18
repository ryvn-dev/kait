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
    mainClass.set("dev.ryvn.kait.examples.LiveTestKt")
}

dependencies {
    implementation(project(":kait-core"))
    implementation(project(":kait-openai"))
    implementation(libs.ktor.client.cio)
}
