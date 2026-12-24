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
    mainClass.set("dev.ryvn.kait.examples.sheets.SheetChatKt")
}

dependencies {
    implementation(project(":kait"))
    implementation(project(":kait-test"))
    implementation(project(":kait-tools-sheets"))
    implementation(project(":kait-tools-sql"))
    implementation(project(":kait-tools-code"))
    implementation(project(":kait-store-jdbc"))
    implementation(libs.sqlite.jdbc)

    testImplementation(libs.poi.ooxml)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}
