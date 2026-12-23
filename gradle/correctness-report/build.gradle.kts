plugins {
    alias(libs.plugins.kotlin.jvm)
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
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
    val root = rootProject.layout.projectDirectory
    systemProperty("kait.repository", root.asFile.path)
    // BoundedSuitesTest reads the committed evidence, the suite manifest and the model inputs.
    inputs.dir(root.dir("verification/evidence")).withPropertyName("evidence").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(root.dir("verification/tla")).withPropertyName("models").withPathSensitivity(PathSensitivity.RELATIVE)
    // ApiTextTest renders the API text of kait-api and kait-core.
    inputs.dir(root.dir("kait-api/src/main/kotlin")).withPropertyName("kaitApiSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(root.dir("kait-core/src/main/kotlin")).withPropertyName("kaitCoreSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(root.file("verification/suites.json")).withPropertyName("suites").withPathSensitivity(PathSensitivity.RELATIVE)
}
