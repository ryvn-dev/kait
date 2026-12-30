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

// Where the released modules and the worker compiled against them lie, for the tests that start a JVM on them.
val releasedClasspath = configurations.create("releasedClasspath") { isCanBeConsumed = false }
val newestReleasedClasspath = configurations.create("newestReleasedClasspath") { isCanBeConsumed = false }
val earlierReleasedClasspath = configurations.create("earlierReleasedClasspath") { isCanBeConsumed = false }

dependencies {
    api(project(":kait-api"))
    api(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)

    testImplementation(project(":kait-core"))
    testImplementation(project(":kait-middleware"))
    testImplementation(project(":kait-test"))
    testImplementation(project(":kait-strategies"))
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    testImplementation(libs.postgresql)
    releasedClasspath(project(path = ":released-version", configuration = "releasedClasspath"))
    newestReleasedClasspath(project(path = ":released-version", configuration = "newestReleasedClasspath"))
    earlierReleasedClasspath(project(path = ":released-version", configuration = "earlierReleasedClasspath"))
}

// The tests read what the module logs through a capturing SLF4J provider; the published module binds none.
kotlin.sourceSets.named("test") {
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/kotlin"))
    // RunLeasesContract: what InMemoryExecutionStore and JdbcExecutionStore both do as RunLeases.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-leases-contract/kotlin"))
    // RunRecordsContract: what InMemoryExecutionStore and JdbcExecutionStore both record and read as RunRecords.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-contract/kotlin"))
    // The worker of :released-version, compiled here against this build: each version runs what was compiled for it.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/released-version/src/main/kotlin"))
    // Writes plain content with this build's store, as a release does in a process of its own.
    kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/released-version/src/newest/kotlin"))
}
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/test-logging/resources")) }

// RunRecordsReplayExtension: every run record these tests leave replays.
kotlin.sourceSets.named("test") { kotlin.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/kotlin")) }
sourceSets.named("test") { resources.srcDir(rootProject.layout.projectDirectory.dir("gradle/run-records-replay/resources")) }

// The tests of what the stores do, once more with every store writing through a codec: what is green in test is green here.
val testWithCodec = tasks.register<Test>("testWithCodec") {
    group = "verification"
    description = "Runs the store tests again with a codec for stored content (KAIT_TEST_POSTGRES_URL set: on PostgreSQL too)."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("also-with-codec")
        excludeTags("reads-plain-columns")
    }
    systemProperty("kait.test.codec", "true")
    inputs.property(
        "postgresContractEnabled",
        providers.environmentVariable("KAIT_TEST_POSTGRES_URL").map { it.isNotBlank() }.orElse(false),
    )
    shouldRunAfter(tasks.test)
}

tasks.check { dependsOn(testWithCodec) }

tasks.test {
    useJUnitPlatform()
    // StoresDocExampleTest reads docs/stores.md, so a change to it reruns the test.
    inputs.file(rootProject.layout.projectDirectory.file("docs/stores.md"))
        .withPropertyName("storesPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // TwoVersionTest runs the query of docs/compatibility.md.
    inputs.file(rootProject.layout.projectDirectory.file("docs/compatibility.md"))
        .withPropertyName("compatibilityPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // JdbcStoredContentTest compares the columns that docs/guide/encrypt-stored-text.md lists with the tables.
    inputs.file(rootProject.layout.projectDirectory.file("docs/guide/encrypt-stored-text.md"))
        .withPropertyName("encryptPage")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // RunRecordFormatCopyTest compares this module's RunRecordFormat.kt with kait-core's.
    inputs.file(rootProject.layout.projectDirectory.file("kait-core/src/main/kotlin/dev/ryvn/kait/core/RunRecordFormat.kt"))
        .withPropertyName("coreRunRecordFormat")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Paths from this module's directory, where the tests run, and no lambda in jvmArgumentProviders: a lambda of this script
    // counts as changed once a signing key is set, and the tests ran again right before an upload.
    inputs.files(releasedClasspath).withPropertyName("releasedClasspath").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("kait.released.classpath", "../gradle/released-version/build/released-classpath.txt")
    inputs.files(newestReleasedClasspath).withPropertyName("newestReleasedClasspath").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("kait.released.newest.classpath", "../gradle/released-version/build/newest-released-classpath.txt")
    inputs.files(earlierReleasedClasspath).withPropertyName("earlierReleasedClasspath").withPathSensitivity(PathSensitivity.NONE)
    systemProperty("kait.released.earlier.classpath", "../gradle/released-version/build/earlier-released-classpath.txt")
    inputs.property(
        "postgresContractEnabled",
        providers.environmentVariable("KAIT_TEST_POSTGRES_URL").map { it.isNotBlank() }.orElse(false),
    )
}
