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
    // api: the constructor takes the store and the model. The core artifact only: the application brings both.
    api(libs.langchain4j.core)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-test"))
    testImplementation(testFixtures(project(":kait-rag")))
    // For the in-memory store, which the core artifact does not have.
    testImplementation(libs.langchain4j)
    // For the tests on a real vector store, which run only when KAIT_TEST_PGVECTOR_URL names a database.
    testImplementation(libs.langchain4j.pgvector)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    listOf("KAIT_TEST_PGVECTOR_URL", "KAIT_TEST_PGVECTOR_INDEX", "KAIT_TEST_PGVECTOR_SETTINGS", "KAIT_TEST_PGVECTOR_BULK").forEach { variable ->
        inputs.property(variable, providers.environmentVariable(variable).orElse(""))
    }
}
