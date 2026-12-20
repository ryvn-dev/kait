plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    sourceSets.named("main") {
        kotlin.setSrcDirs(listOf("kotlin"))
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

sourceSets.named("main") {
    java.setSrcDirs(emptyList<String>())
    resources.setSrcDirs(listOf("resources"))
}

dependencies {
    compileOnly(libs.dokka.core)
    compileOnly(libs.dokka.base)
}
