package dev.ryvn.kait.test

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * The test that prints a report, and how its reader runs it once more in the words of the build it belongs to. [type] and [method]
 * are null when it could not be told which test it is. [classes] is the folder its class was loaded from, when that is known.
 */
internal class ThisTest(
    private val type: String?,
    private val method: String?,
    directory: Path,
    private val gradleRunsIt: Boolean,
    private val classes: Path? = null,
) {
    private enum class Build { Gradle, Maven }

    private val directory: Path = directory.toAbsolutePath().normalize()

    /** A folder may have the files of both, as a sample that shows each does; a worker of Gradle says that it is one. */
    private val build: Build? = run {
        val gradle = gradleFiles.any { Files.exists(this.directory.resolve(it)) }
        val maven = Files.exists(this.directory.resolve("pom.xml"))
        when {
            gradle && (gradleRunsIt || !maven) -> Build.Gradle
            maven -> Build.Maven
            else -> null
        }
    }

    /** What a run needs besides the test, so that a build that finds nothing changed does not skip it. */
    val again: String = if (build == Build.Maven) "" else ", in Gradle with --rerun"

    /** The name of a file of this test: letters, digits, `.`, `_` and `-`, and never too long for a file system. */
    val fileName: String = run {
        val whole = listOfNotNull(type, method).joinToString(".").ifEmpty { "unknown-test" }
        val name = whole.replace(notForAFile, "-").trim('-')
        if (name.toByteArray().size <= MOST_BYTES) name else name.take(CUT_TO) + "-" + hashOf(whole)
    }

    /**
     * The folder that the build of this test writes to. The folder of the test's classes shows it also where a build has moved it;
     * a class that comes from elsewhere, such as another module, does not count. Null when no build is known, or it has no such folder.
     */
    fun buildFolder(): Path? = folderAboveClasses()?.takeIf { it.startsWith(directory) } ?: when (build) {
        Build.Gradle -> directory.resolve("build")
        Build.Maven -> directory.resolve("target")
        null -> null
    }?.takeIf { Files.isDirectory(it) }

    /** Gradle has the classes in `classes/<language>/<source set>` of that folder, and Maven in `test-classes`. */
    private fun folderAboveClasses(): Path? {
        val from = classes?.toAbsolutePath()?.normalize() ?: return null
        return when (build) {
            Build.Gradle -> from.parent?.parent?.takeIf { it.fileName?.toString() == "classes" }?.parent
            Build.Maven -> from.takeIf { it.fileName?.toString() == "test-classes" }?.parent
            null -> null
        }
    }

    /** How to run this test alone with the environment variable [variable], which gets [value] as a shell reads it. */
    fun commandWith(variable: String, value: String): String = when (build) {
        Build.Gradle -> "$variable=$value ${tool("gradlew", "gradle", "-p")} test --rerun --tests ${name(".") { it }}"
        // Surefire ends a name at a comma or a plus sign, and a star stands for any text.
        Build.Maven -> "$variable=$value ${tool("mvnw", "mvn", "-f")} test -Dtest=${name("#") { it.replace(Regex("[^\\p{L}\\p{N}_*]+"), "*") }}"
        null -> "set $variable=$value in the environment of ${if (type == null) "this test" else "the test ${name(".") { it }}"} and run no other test with it"
    }

    /** The [wrapper] of the build from its own folder, with [option] for the folder of this test; [installed] when there is no wrapper. */
    private fun tool(wrapper: String, installed: String, option: String): String {
        val root = generateSequence(directory) { it.parent }.firstOrNull { Files.exists(it.resolve(wrapper)) } ?: return installed
        val project = root.relativize(directory).joinToString("/")
        return "./$wrapper" + if (project.isEmpty()) "" else " $option $project"
    }

    private fun name(separator: String, form: (String) -> String): String {
        if (type == null) return "\"<this test>\""
        val whole = if (method == null) type else type + separator + form(method.replace(notForAShell, "*"))
        return if ('$' in whole) "'$whole'" else "\"$whole\""
    }

    companion object {
        private val gradleFiles = listOf("build.gradle.kts", "build.gradle", "settings.gradle.kts", "settings.gradle")
        private val notForAShell = Regex("[\"'`\\\\!$]+")
        private val notForAFile = Regex("[^\\p{L}\\p{N}._]+")

        /** A name on most file systems has 255 bytes at most, and a character up to 3. */
        private const val MOST_BYTES = 200
        private const val CUT_TO = 60
        private val testAnnotation = Regex("\\w*Test|TestFactory|TestTemplate")

        /** The test that runs on this thread, as the annotation on a method that was called says it. */
        fun here(): ThisTest {
            val test = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE).walk { called ->
                called.filter { isTest(it.declaringClass, it.methodName) }.findFirst()
            }.orElse(null)
            return ThisTest(
                test?.declaringClass?.name?.substringAfterLast('.'), test?.methodName, Path.of(""), System.getProperty("org.gradle.test.worker") != null,
                test?.declaringClass?.let(::folderOf),
            )
        }

        private fun folderOf(type: Class<*>): Path? = try {
            type.protectionDomain?.codeSource?.location?.let { Path.of(it.toURI()) }
        } catch (_: Exception) {
            null
        }

        private fun hashOf(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(4).joinToString("") { "%02x".format(it) }

        private fun isTest(type: Class<*>, method: String): Boolean = try {
            type.declaredMethods.any { found ->
                found.name == method && found.annotations.any { testAnnotation.matches(it.annotationClass.java.simpleName) }
            }
        } catch (_: LinkageError) {
            false
        }
    }
}
