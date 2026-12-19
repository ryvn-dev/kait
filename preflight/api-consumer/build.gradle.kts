plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

layout.buildDirectory.set(file("../../build/preflight-api-consumer"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew preflight from the repository root.")

// A second runtime: kait-api for main code, kait-test for tests, never kait-core.
dependencies {
    implementation("io.github.ryvn-dev:kait-api:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-test:$kaitVersion")
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "io.github.ryvn-dev" && requested.name in setOf("kait", "kait-core")) {
            throw GradleException("The api-only consumer resolved ${requested.name} through $name; it may use kait-api and kait-test only.")
        }
    }
}

tasks.test {
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
}
