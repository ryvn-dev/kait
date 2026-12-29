plugins {
    alias(libs.plugins.kotlin.jvm)
}

layout.buildDirectory.set(file("../../build/preflight-bom-consumer"))

val kaitVersion = providers.gradleProperty("kaitVersion").orNull
    ?: error("Pass -PkaitVersion=<version>, or run ./gradlew rehearseRelease from the repository root.")

// The BOM is the only Kait artifact with a version here.
dependencies {
    implementation(platform("io.github.ryvn-dev:kait-bom:$kaitVersion"))
    implementation("io.github.ryvn-dev:kait")
    implementation("io.github.ryvn-dev:kait-mcp")
    implementation("io.github.ryvn-dev:kait-otel")
    implementation("io.github.ryvn-dev:kait-rag")
    implementation("io.github.ryvn-dev:kait-rag-langchain4j")
    implementation("io.github.ryvn-dev:kait-rag-pdf")
    implementation("io.github.ryvn-dev:kait-strategies")
    implementation("io.github.ryvn-dev:kait-tools-code")
    implementation("io.github.ryvn-dev:kait-tools-files")
    implementation("io.github.ryvn-dev:kait-tools-sheets")
    implementation("io.github.ryvn-dev:kait-tools-sql")
    testImplementation("io.github.ryvn-dev:kait-test")
    testImplementation(testFixtures("io.github.ryvn-dev:kait-rag"))
    testImplementation(libs.sqlite.jdbc)
    // An embedding store is the application's own; this one is in memory.
    testImplementation(libs.langchain4j)
    testImplementation(libs.kotlin.test.junit5)
}

tasks.test {
    useJUnitPlatform()
    outputs.cacheIf { false }
    outputs.upToDateWhen { false }
}

tasks.register("checkBomVersions") {
    description = "Checks that every Kait module on the test classpath has the version of kait-bom, which alone names one."
    val root = configurations.testRuntimeClasspath.flatMap { it.incoming.resolutionResult.rootComponent }
    val expected = kaitVersion
    doLast {
        val resolved = mutableMapOf<String, String>()
        val queue = ArrayDeque(listOf(root.get()))
        val seen = mutableSetOf(root.get().id)
        while (queue.isNotEmpty()) {
            queue.removeFirst().dependencies.forEach { dependency ->
                val selected = (dependency as? org.gradle.api.artifacts.result.ResolvedDependencyResult)?.selected
                    ?: throw GradleException("Not resolved: ${dependency.requested.displayName}")
                (selected.id as? ModuleComponentIdentifier)?.takeIf { it.group == "io.github.ryvn-dev" }?.let { resolved[it.module] = it.version }
                if (seen.add(selected.id)) queue += selected
            }
        }
        val wrong = resolved.filterValues { it != expected }
        val missing = setOf(
            "kait", "kait-api", "kait-core", "kait-mcp", "kait-otel", "kait-rag", "kait-rag-langchain4j", "kait-rag-pdf",
            "kait-strategies", "kait-test", "kait-tools-code", "kait-tools-files", "kait-tools-sheets", "kait-tools-sql",
        ) - resolved.keys
        if (wrong.isNotEmpty() || missing.isNotEmpty()) {
            throw GradleException("With versions from kait-bom:$expected alone, $wrong have another version and $missing are missing.")
        }
        logger.lifecycle("BOM consumer: ${(resolved - "kait-bom").toSortedMap().keys.joinToString()} resolved at $expected, which only kait-bom names.")
    }
}
