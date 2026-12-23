plugins {
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    explicitApi()
    @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
    abiValidation()
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(project(":kait-rag"))
    // Not api: no parser type is public. Not compile-only: the module extends the parser's classes, so it fixes the
    // version (checkRagPdfBudget holds what comes with it).
    implementation(libs.pdfbox)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(testFixtures(project(":kait-rag")))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
