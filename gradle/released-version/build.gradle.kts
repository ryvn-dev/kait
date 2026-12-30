import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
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

/** The newest release, which writes the stored runs and whose processes the tests run beside this build. */
val released: String = libs.versions.kait.released.asProvider().get()

/** An earlier release whose processes may still run beside this build, as docs/compatibility.md tells it; the tests run them too. */
val releasedEarlier: String = libs.versions.kait.released.earlier.get()

/** The release whose processes and compiled applications the tests run beside this build, as docs/compatibility.md tells it. */
val upgradedFrom: String = libs.versions.kait.upgraded.from.get()

/** Modules first published in the release after the named one, so not on Maven Central at that version. */
val firstPublishedAfter = mapOf(
    "0.2.0-alpha.2" to setOf(
        "kait-mcp", "kait-otel", "kait-rag", "kait-rag-langchain4j", "kait-rag-pdf", "kait-strategies", "kait-tools-code",
        "kait-tools-files", "kait-tools-sheets", "kait-tools-sql",
    ),
    "0.3.0-alpha.1" to setOf("kait-tools-files"),
)
fun publishedAt(version: String): List<String> = rootProject.file("gradle/modules.txt").readLines()
    .map { it.trim().split(Regex("\\s+")) }
    .filter { it.size == 3 && it[1] == "published" }
    .map { it[0] }
    .filter { it != "kait-bom" && it !in firstPublishedAfter[version].orEmpty() }

// The same worker and writer, compiled against the newest release, and all of it once more against the earlier one.
val newest: SourceSet = sourceSets.create("newest") { kotlin.srcDir("src/main/kotlin") }
val earlier: SourceSet = sourceSets.create("earlier") { kotlin.srcDirs("src/main/kotlin", "src/newest/kotlin") }

dependencies {
    publishedAt(upgradedFrom).forEach { implementation("io.github.ryvn-dev:$it:$upgradedFrom") }
    for ((name, version) in listOf("newestImplementation" to released, "earlierImplementation" to releasedEarlier)) {
        publishedAt(version).forEach { name("io.github.ryvn-dev:$it:$version") }
        name(libs.kotlinx.serialization.json)
        name(libs.sqlite.jdbc)
        name(libs.postgresql)
    }
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sqlite.jdbc)
    implementation(libs.postgresql)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
}

// The tests are compiled against the released modules and run on those of this build, as an application is whose Kait
// jars were replaced and which was not compiled again. The consumers of preflight are among them.
sourceSets.test {
    kotlin.srcDir(rootProject.file("preflight/consumer/src/test/kotlin"))
}
configurations.testRuntimeClasspath {
    resolutionStrategy.dependencySubstitution {
        publishedAt(upgradedFrom).forEach { substitute(module("io.github.ryvn-dev:$it")).using(project(":$it")) }
    }
}
// A few tests need what only this build has, such as a tool that keeps a file, next to a class compiled against the
// released modules. They are compiled against this build, see the classes of the tests above, and run with them.
val withThisBuild: SourceSet = sourceSets.create("withThisBuild") {
    compileClasspath += sourceSets.test.get().output
    runtimeClasspath += sourceSets.test.get().output
}
dependencies {
    "withThisBuildImplementation"(project(":kait-api"))
    "withThisBuildImplementation"(project(":kait-core"))
    "withThisBuildImplementation"(project(":kait-test"))
    "withThisBuildImplementation"(libs.kotlinx.serialization.json)
    "withThisBuildImplementation"(libs.kotlin.test.junit5)
    "withThisBuildImplementation"(libs.kotlinx.coroutines.test)
}
tasks.test {
    useJUnitPlatform()
    testClassesDirs += withThisBuild.output.classesDirs
    classpath += withThisBuild.output
}

val checkReleasedModules = tasks.register("checkReleasedModules") {
    group = "verification"
    description = "Checks that every module of the three released versions (kait-released, kait-released-earlier and kait-upgraded-from in gradle/libs.versions.toml) resolves from Maven Central at its version and that no module of this build takes its place."
    val versions = mapOf(upgradedFrom to sourceSets.main.get(), releasedEarlier to earlier, released to newest).map { (version, compiled) ->
        val artifacts = configurations.named(compiled.runtimeClasspathConfigurationName).flatMap { it.incoming.artifacts.resolvedArtifacts }
        Triple(version, publishedAt(version).map { "io.github.ryvn-dev:$it:$version" }.toSet(), artifacts)
    }
    inputs.property("expected", versions.flatMap { it.second })
    doLast {
        for ((version, expected, artifacts) in versions) {
            val kait = artifacts.get().map { it.id.componentIdentifier }.filter { "kait" in it.displayName }
            val fromCentral = kait.filterIsInstance<ModuleComponentIdentifier>().map { it.displayName }.toSet()
            val fromThisBuild = kait.filter { it !is ModuleComponentIdentifier }.map { it.displayName }
            if (fromThisBuild.isNotEmpty() || fromCentral != expected) {
                throw GradleException(
                    "The released version should resolve ${expected.sorted()} from Maven Central; it resolved ${fromCentral.sorted()} " +
                        "and took $fromThisBuild from this build.",
                )
            }
            logger.lifecycle("Released version: ${fromCentral.size} modules of $version resolved from Maven Central, none from this build.")
        }
    }
}
tasks.check { dependsOn(checkReleasedModules) }

// Other projects cannot resolve the released modules next to their own of the same name, so they are given the files.
val writeReleasedClasspath = tasks.register("writeReleasedClasspath") {
    val classpath = files(tasks.jar, configurations.runtimeClasspath)
    val list = layout.buildDirectory.file("released-classpath.txt")
    inputs.files(classpath).withPropertyName("classpath").withPathSensitivity(PathSensitivity.ABSOLUTE)
    outputs.file(list)
    doLast { list.get().asFile.writeText(classpath.asPath) }
}
val releasedClasspath = configurations.consumable("releasedClasspath")
artifacts { add(releasedClasspath.name, writeReleasedClasspath) }

// The same for the newest release and for the earlier one.
for (compiled in listOf(newest, earlier)) {
    val write = tasks.register("write${compiled.name.replaceFirstChar(Char::uppercase)}ReleasedClasspath") {
        val classpath = files(compiled.runtimeClasspath)
        val list = layout.buildDirectory.file("${compiled.name}-released-classpath.txt")
        inputs.files(classpath).withPropertyName("classpath").withPathSensitivity(PathSensitivity.ABSOLUTE)
        outputs.file(list)
        doLast { list.get().asFile.writeText(classpath.asPath) }
    }
    val given = configurations.consumable("${compiled.name}ReleasedClasspath")
    artifacts { add(given.name, write) }
}

tasks.register<JavaExec>("writeStoredRuns") {
    group = "verification"
    description = "Has the newest released version write a database of runs in every phase to kait-store-jdbc/src/test/resources/released/<version>, with what it reads of them and how it continues them. With KAIT_TEST_POSTGRES_URL set and pg_dump on the PATH it also writes a PostgreSQL dump. Run it once for a new release; the files are kept as written."
    dependsOn(checkReleasedModules)
    classpath = newest.runtimeClasspath
    mainClass.set("dev.ryvn.kait.released.StoredRunsWriter")
    args(rootProject.file("kait-store-jdbc/src/test/resources/released/$released").path, released)
}
