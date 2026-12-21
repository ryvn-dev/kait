plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()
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
    api(libs.kotlinx.serialization.json)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.postgresql)
}

tasks.test {
    useJUnitPlatform()
    // StoresDocExampleTest reads docs/stores.md, so a change to it reruns the test.
    inputs.file(rootProject.layout.projectDirectory.file("docs/stores.md"))
        .withPropertyName("storesPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property(
        "postgresContractEnabled",
        providers.environmentVariable("KAIT_TEST_POSTGRES_URL").map { it.isNotBlank() }.orElse(false),
    )
}
