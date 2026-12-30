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
    testImplementation(project(":kait-otel"))
    testImplementation(project(":kait-rag"))
    testImplementation(testFixtures(project(":kait-rag")))
    testImplementation(project(":kait-rag-langchain4j"))
    testImplementation(project(":kait-store-jdbc"))
    testImplementation(project(":kait-strategies"))
    testImplementation(project(":kait-tools-code"))
    testImplementation(project(":kait-tools-files"))
    testImplementation(project(":kait-tools-sql"))
    testImplementation(libs.ktor.server.auth)
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.spring.context)
    testImplementation(libs.spring.jdbc)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    // The documented agents read their key from the environment and openAi refuses a missing one (KAIT-E225);
    // the tests only build them, so a placeholder stands in for it and no request is sent.
    environment("OPENAI_API_KEY", "placeholder-not-a-key")
    // DocsPagesTest and the tests of printed reports read these pages from the repository root.
    inputs.files(
        rootProject.files("README.md", "AGENTS.md", "DESIGN.md", "llms.txt", "llms-full.txt", "examples/README.md", "site/home.md"),
        rootProject.fileTree("docs") { include("**/*.md") },
        rootProject.fileTree(rootDir) { include("kait*/README.md") },
    ).withPropertyName("docPages").withPathSensitivity(PathSensitivity.RELATIVE)
    // It also compares the error codes of the sources with the errors page.
    inputs.files(rootProject.fileTree(rootDir) { include("kait*/src/main/**/*.kt") })
        .withPropertyName("sourcesWithErrorCodes").withPathSensitivity(PathSensitivity.RELATIVE)
}
