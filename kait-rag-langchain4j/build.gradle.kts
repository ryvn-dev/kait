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
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
