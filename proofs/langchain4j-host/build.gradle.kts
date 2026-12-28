plugins {
    java
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    // Pinned here and not in the version catalog: only this proof runs on it.
    implementation("dev.langchain4j:langchain4j:1.25.1")
    // For RecordedBookingTools alone; the desk and BookingTools have no line of Kait.
    implementation(project(":kait-store-jdbc"))

    testImplementation(project(":kait-test"))
    testImplementation(project(":kait-core"))
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.junit.jupiter.api)
    testRuntimeOnly(libs.junit.jupiter.engine)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    // GuidePageTest compares its Java blocks with the sources.
    inputs.file(rootProject.file("docs/guide/langchain4j.md")).withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
