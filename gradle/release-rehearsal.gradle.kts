import java.util.jar.JarFile
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.w3c.dom.Element
import org.w3c.dom.NodeList

@Suppress("UNCHECKED_CAST")
val publishedDescriptions = rootProject.extra["publishedModuleDescriptions"] as Map<String, String>
@Suppress("UNCHECKED_CAST")
val pinnedModuleNames = rootProject.extra["automaticModuleNames"] as Map<String, String>
@Suppress("UNCHECKED_CAST")
val rehearsalBuildTasks = rootProject.extra["buildTaskPaths"] as List<String>
val rehearsalRepository = layout.buildDirectory.dir("preflight-repo")
val publishTasks = publishedDescriptions.keys.map { "$it:publishAllPublicationsToPreflightRepository" }

val testLibraryPattern = Regex("""^(junit:.*|org\.junit[.:].*|org\.jetbrains\.kotlin:kotlin-test.*|org\.jetbrains\.kotlinx:kotlinx-coroutines-test|io\.ktor:ktor-(server-test-host|client-mock)|io\.mockk:.*|org\.mockito:.*|org\.testcontainers:.*)$""")

fun typeReferences(abiDump: File): Set<String> =
    Regex("""[a-z][\w]*(?:/[\w]+)*/[A-Z][\w$]*""").findAll(abiDump.readText()).map { it.value }.toSet()

val classesIn: (String) -> Set<String> = { coordinate ->
    val jar = configurations.detachedConfiguration(dependencies.create(coordinate)).apply {
        isTransitive = false
        attributes {
            attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
            attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
            attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
            attribute(TargetJvmEnvironment.TARGET_JVM_ENVIRONMENT_ATTRIBUTE, objects.named(TargetJvmEnvironment.STANDARD_JVM))
        }
    }.singleFile
    JarFile(jar).use { file -> file.entries().toList().map { it.name }.filter { it.endsWith(".class") }.map { it.removeSuffix(".class") }.toSet() }
}

fun publicClassPages(abiDump: File): List<String> =
    abiDump.readLines()
        .mapNotNull { Regex("""^public .*class ([\w/]+)(?: |$)""").find(it)?.groupValues?.get(1) }
        .filter { !it.endsWith("Kt") }
        .map { binaryName ->
            val simpleName = binaryName.substringAfterLast('/')
            val kebab = simpleName.replace(Regex("[A-Z]")) { "-" + it.value.lowercase() }
            "${binaryName.substringBeforeLast('/').replace('/', '.')}/$kebab/index.html"
        }

val verifyPublishedArtifacts = tasks.register("verifyPublishedArtifacts") {
    group = "verification"
    description = "Checks every publication in build/preflight-repo: jar, sources jar, javadoc jar with Dokka HTML, the API text in jar and sources jar, POM fields, Gradle module metadata, the pinned module name, that POM and module metadata declare the same dependencies, no test library in a POM scope, and no runtime-scope library in the public API."
    dependsOn(publishTasks)
    mustRunAfter(rehearsalBuildTasks)
    outputs.upToDateWhen { false }
    val repository = rehearsalRepository
    val artifactVersion = project.version.toString()
    val group = project.group.toString()
    val descriptions = publishedDescriptions.mapKeys { it.key.removePrefix(":") }
    val moduleNames = pinnedModuleNames
    doLast {
        val problems = mutableListOf<String>()
        val documentedClasses = mutableListOf<String>()
        val xpath = XPathFactory.newInstance().newXPath()
        fun parse(file: File): Element = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(file).documentElement
        fun Element.text(path: String): String = xpath.evaluate(path, this).trim()
        fun entries(jar: File): List<String> = JarFile(jar).use { file -> file.entries().toList().map { it.name } }

        descriptions.forEach { (artifact, description) ->
            val directory = repository.get().asFile.resolve("${group.replace('.', '/')}/$artifact/$artifactVersion")
            val base = "$artifact-$artifactVersion"
            val files = listOf("$base.jar", "$base-sources.jar", "$base-javadoc.jar", "$base.pom", "$base.module").associateWith { directory.resolve(it) }
            val missing = files.filterValues { !it.isFile }.keys
            if (missing.isNotEmpty()) {
                problems += "$artifact: missing ${missing.sorted()} in ${directory.relativeTo(rootDir).invariantSeparatorsPath}"
                return@forEach
            }

            val pinned = JarFile(directory.resolve("$base.jar")).use { it.manifest?.mainAttributes?.getValue("Automatic-Module-Name") }
            if (pinned != moduleNames.getValue(artifact)) problems += "$artifact: jar manifest Automatic-Module-Name is ${pinned ?: "missing"}, expected ${moduleNames.getValue(artifact)}"
            val apiText = "META-INF/kait/$artifact.api.txt"
            val apiTexts = listOf("$base.jar", "$base-sources.jar").associateWith { name ->
                JarFile(directory.resolve(name)).use { jar -> jar.getJarEntry(apiText)?.let { jar.getInputStream(it).readBytes().decodeToString() } }
            }
            apiTexts.filterValues { it?.startsWith("$artifact $artifactVersion\n") != true }.keys
                .forEach { problems += "$artifact: $it has no $apiText that starts with `$artifact $artifactVersion`" }
            if (apiTexts.values.toSet().size != 1) problems += "$artifact: jar and sources jar hold different $apiText files"
            val sources = entries(directory.resolve("$base-sources.jar")).filter { it.endsWith(".kt") }
            if (artifact != "kait" && sources.isEmpty()) problems += "$artifact: sources jar holds no .kt files"
            val javadoc = entries(directory.resolve("$base-javadoc.jar")).toSet()
            if (artifact == "kait") {
                if (javadoc.any { !it.startsWith("META-INF/") }) problems += "kait: javadoc jar should hold only a manifest (the umbrella artifact has no code), it holds ${javadoc.sorted()}"
            } else {
                val publicClasses = publicClassPages(rootDir.resolve("$artifact/api/$artifact.api"))
                val documented = publicClasses.filter { page -> javadoc.any { it.endsWith(page) } }
                when {
                    "index.html" !in javadoc -> problems += "$artifact: javadoc jar has no index.html (${javadoc.size} entries); it should hold the Dokka HTML of dokkaGeneratePublicationHtml"
                    documented.isEmpty() -> problems += "$artifact: javadoc jar has no page for any of its ${publicClasses.size} public classes (looked for ${publicClasses.take(3)} ...)"
                    else -> documentedClasses += "$artifact ${documented.size}/${publicClasses.size}"
                }
            }

            val pom = parse(directory.resolve("$base.pom"))
            val required = mapOf(
                "groupId" to group,
                "artifactId" to artifact,
                "version" to artifactVersion,
                "name" to artifact,
                "description" to description,
                "url" to "https://github.com/ryvn-dev/kait",
            )
            required.forEach { (field, value) ->
                val actual = pom.text("/*[local-name()='project']/*[local-name()='$field']")
                if (actual != value) problems += "$artifact: POM <$field> is '$actual', expected '$value'"
            }
            listOf(
                "licenses/license/name", "licenses/license/url",
                "developers/developer/id", "developers/developer/name",
                "scm/url", "scm/connection", "scm/developerConnection",
            ).forEach { path ->
                val query = "/*[local-name()='project']/" + path.split('/').joinToString("/") { "*[local-name()='$it']" }
                if (pom.text(query).isEmpty()) problems += "$artifact: POM has no <${path.replace("/", "><")}>"
            }
            val pomDependencies = xpath.evaluate("/*[local-name()='project']/*[local-name()='dependencies']/*[local-name()='dependency']", pom, XPathConstants.NODESET) as NodeList
            val byScope = (0 until pomDependencies.length).map { pomDependencies.item(it) as Element }.groupBy(
                { it.text("*[local-name()='scope']").ifEmpty { "compile" } },
                { "${it.text("*[local-name()='groupId']")}:${it.text("*[local-name()='artifactId']").removeSuffix("-jvm")}:${it.text("*[local-name()='version']")}" },
            )
            val unexpectedScopes = byScope.keys - setOf("compile", "runtime")
            if (unexpectedScopes.isNotEmpty()) problems += "$artifact: POM uses scopes $unexpectedScopes"
            byScope.forEach { (scope, coordinates) ->
                coordinates.map { it.substringBeforeLast(':') }
                    .filter { testLibraryPattern.matches(it) }
                    .forEach { problems += "$artifact: POM puts the test library $it in $scope scope, so every user gets it; keep it testImplementation" }
            }
            if (artifact != "kait") {
                val abiTypes = typeReferences(rootDir.resolve("$artifact/api/$artifact.api"))
                val runtimeOnly = (0 until pomDependencies.length).map { pomDependencies.item(it) as Element }
                    .filter { it.text("*[local-name()='scope']") == "runtime" }
                    .map { "${it.text("*[local-name()='groupId']")}:${it.text("*[local-name()='artifactId']")}:${it.text("*[local-name()='version']")}" }
                runtimeOnly.forEach { coordinate ->
                    val exposed = classesIn(coordinate).intersect(abiTypes)
                    if (exposed.isNotEmpty()) {
                        problems += "$artifact: POM declares $coordinate runtime scope, but the public API uses ${exposed.sorted().take(3)}; a Maven user needs it to compile, so declare it api"
                    }
                }
            }

            @Suppress("UNCHECKED_CAST")
            val metadata = groovy.json.JsonSlurper().parse(directory.resolve("$base.module")) as Map<String, Any?>
            val component = metadata["component"] as Map<String, Any?>
            if (listOf(component["group"], component["module"], component["version"]) != listOf(group, artifact, artifactVersion)) {
                problems += "$artifact: module metadata names ${component["group"]}:${component["module"]}:${component["version"]}"
            }
            @Suppress("UNCHECKED_CAST")
            val variants = (metadata["variants"] as List<Map<String, Any?>>).associateBy { it["name"] as String }
            val wantedVariants = setOf("apiElements", "runtimeElements", "sourcesElements")
            if (!variants.keys.containsAll(wantedVariants)) problems += "$artifact: module metadata variants are ${variants.keys.sorted()}, expected at least ${wantedVariants.sorted()}"
            variants.values.forEach { variant ->
                @Suppress("UNCHECKED_CAST")
                (variant["files"] as List<Map<String, Any?>>?).orEmpty().forEach { file ->
                    if (!directory.resolve(file["url"] as String).isFile) problems += "$artifact: module metadata variant ${variant["name"]} points at missing ${file["url"]}"
                }
            }
            fun dependencies(variant: String): Set<String> {
                @Suppress("UNCHECKED_CAST")
                val declared = (variants[variant]?.get("dependencies") as List<Map<String, Any?>>?).orEmpty()
                return declared.map { dependency ->
                    @Suppress("UNCHECKED_CAST")
                    val version = (dependency["version"] as Map<String, Any?>?)?.get("requires")
                    "${dependency["group"]}:${(dependency["module"] as String).removeSuffix("-jvm")}:$version"
                }.toSet()
            }
            val pomCompile = byScope["compile"].orEmpty().toSet()
            val pomRuntime = pomCompile + byScope["runtime"].orEmpty()
            if (pomCompile != dependencies("apiElements")) {
                problems += "$artifact: POM compile scope ${pomCompile.sorted()} differs from module metadata apiElements ${dependencies("apiElements").sorted()}"
            }
            if (pomRuntime != dependencies("runtimeElements")) {
                problems += "$artifact: POM compile + runtime scope ${pomRuntime.sorted()} differs from module metadata runtimeElements ${dependencies("runtimeElements").sorted()}"
            }
        }
        if (problems.isNotEmpty()) throw GradleException("Published artifacts in build/preflight-repo are incomplete:\n" + problems.joinToString("\n"))
        logger.lifecycle(
            "Published artifacts: ${descriptions.size} modules each have jar, sources, javadoc, POM and module metadata with matching dependencies and pinned module names, and META-INF/kait/<artifactId>.api.txt in jar and sources jar. " +
                "Javadoc jars hold Dokka HTML with pages for public classes (${documentedClasses.joinToString()}); kait's holds only a manifest.",
        )
    }
}

val preflightMavenConsumer = tasks.register<GradleBuild>("preflightMavenConsumer") {
    group = "verification"
    description = "Builds preflight/maven-consumer against build/preflight-repo, resolving Kait from POMs only; checks the dependencies each artifact exposes, runs an agent on the class path, extends ExecutionStoreContract with JUnit declared by the consumer, not by kait-test, then runs the agent on the module path."
    dir = file("preflight/maven-consumer")
    tasks = listOf("checkPublishedDependencies", "test", "contractTest", "runOnModulePath")
    startParameter.projectProperties = mapOf(
        "kaitRepository" to rehearsalRepository.get().asFile.toURI().toString(),
        "kaitVersion" to version.toString(),
    )
    dependsOn(publishTasks)
    mustRunAfter(rehearsalBuildTasks)
}

tasks.register("rehearseRelease") {
    group = "verification"
    description = "Publishes every publication to build/preflight-repo (unsigned unless a signing key is set) and checks it as a user would: artifact contents, module names, and five consumer builds outside this build (Gradle metadata, the oldest supported consumer Kotlin, the oldest consumer Kotlin of kait-mcp, kait-api alone, Maven-style POM resolution on class path and module path). Uploads nothing."
    dependsOn(verifyPublishedArtifacts)
    dependsOn("preflightModulePath")
    dependsOn("preflightConsumer")
    dependsOn("preflightApiConsumer")
    dependsOn("preflightKotlinFloor")
    dependsOn("preflightMcpKotlinFloor")
    dependsOn(preflightMavenConsumer)
}
