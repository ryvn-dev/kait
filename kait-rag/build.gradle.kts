plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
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
    // The serializers of Citation and Source are public.
    api(libs.kotlinx.serialization.json)

    // PassageSearchContract: whoever extends it brings JUnit, as with ExecutionStoreContract in kait-test.
    testFixturesCompileOnly(libs.junit.jupiter.api)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-middleware"))
    testImplementation(project(":kait-test"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
}
