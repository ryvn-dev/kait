plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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
    api(project(":kait-api"))
    // Compile-only: the application adds the driver it runs (checkToolsSheetsBudget holds this).
    compileOnly(libs.sqlite.jdbc)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(project(":kait-tools-sql"))
    testImplementation(libs.sqlite.jdbc)
    // A second implementation of the format, to write the workbooks of the tests and to compare what is read from them.
    testImplementation(libs.poi.ooxml)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
