plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

layout.buildDirectory.set(file("../../build/preflight-consumer"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew preflight from the repository root.")

dependencies {
    testImplementation("io.github.ryvn-dev:kait:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-ktor:$kaitVersion")
    testImplementation("io.github.ryvn-dev:kait-test:$kaitVersion")
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
}
