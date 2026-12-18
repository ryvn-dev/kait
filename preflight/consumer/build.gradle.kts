plugins {
    alias(libs.plugins.kotlin.jvm)
}

layout.buildDirectory.set(file("../../build/preflight-consumer"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew preflight from the repository root.")

dependencies {
    testImplementation("io.github.ryvn-dev:kait-core:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-middleware:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-test:$kaitVersion")
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
}
