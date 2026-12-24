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
    mainClass.set("dev.ryvn.kait.examples.approvalktor.ApprovalServiceKt")
}

dependencies {
    implementation(project(":kait-core"))
    implementation(project(":kait-ktor"))
    implementation(project(":kait-store-jdbc"))
    implementation(project(":kait-test"))
    implementation(libs.ktor.server.cio)
    implementation(libs.sqlite.jdbc)
    implementation(libs.postgresql)

    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

// The PostgreSQL test runs only when KAIT_TEST_POSTGRES_URL names a database. Without one it is excluded here, not
// skipped by JUnit, so no skipped test is reported for it.
val postgresEnabled = providers.environmentVariable("KAIT_TEST_POSTGRES_URL").map { it.isNotBlank() }.orElse(false)

tasks.test {
    useJUnitPlatform()
    testLogging {
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
    inputs.property("postgresEnabled", postgresEnabled)
    if (!postgresEnabled.get()) {
        filter { excludeTestsMatching("dev.ryvn.kait.examples.approvalktor.PostgresApprovalServiceTest") }
    }
}
