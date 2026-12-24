@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal const val MEGABYTE: Long = 1024L * 1024

/** What the model would read of one call: the result, or with [failed] the error. */
internal class Outcome(val text: String, val failed: Boolean, private val cause: Throwable? = null) {
    override fun toString(): String =
        (if (failed) "error result: " else "result: ") + text + (cause?.let { "\ncaused by: ${it.stackTraceToString()}" } ?: "")
}

internal suspend fun CodeSandbox.outcome(
    program: String,
    files: List<Path> = emptyList(),
    onFile: (suspend (Unit, CodeFile) -> Unit)? = null,
): Outcome = try {
    Outcome(kit(files, onFile).run(program), failed = false)
} catch (refusal: ToolException) {
    Outcome(refusal.message.orEmpty(), failed = true, refusal.cause)
}

/** A container as docker inspect shows it. */
internal class SeenContainer(private val json: JsonObject) {
    val name: String = json.text("Name").removePrefix("/")
    val running: Boolean get() = json.at("State").getValue("Running").jsonPrimitive.boolean

    /** The daemon has taken the order to remove it and has not finished. */
    val removing: Boolean get() = json.at("State").text("Status") == "removing"
    val memory: Long get() = json.at("HostConfig").getValue("Memory").jsonPrimitive.long
    val runtime: String get() = json.at("HostConfig").text("Runtime")
    val startedAt: Instant get() = Instant.parse(json.at("State").text("StartedAt"))
    val finishedAt: Instant get() = Instant.parse(json.at("State").text("FinishedAt"))
    val isProbe: Boolean get() = label("dev.ryvn.kait.code.key") == "probe"
    val deadline: Instant get() = Instant.ofEpochSecond(checkNotNull(label("dev.ryvn.kait.code.deadline")).toLong())

    private fun label(key: String) = json.at("Config").at("Labels")[key]?.jsonPrimitive?.contentOrNull
    private fun JsonObject.at(key: String) = getValue(key).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    override fun toString(): String = "$name ${json["State"]}"
}

/**
 * Sandboxes with small limits over the real daemon, and what a plain docker command sees of their containers.
 *
 * The public API does not name its containers, so every bench asks for a memory limit of its own, a few pages above [atLeast]:
 * a container with the module's label and exactly that limit was made by this test, and only such a container is touched.
 */
internal class DockerBench(
    private val directory: Path,
    atLeast: Long = 64 * MEGABYTE,
    private val processes: Int = PROCESSES,
) : AutoCloseable {
    val memory: Long = atLeast + Random.nextLong(1, 4_096) * 4_096
    val results: Path = directory.resolve("results")
    private val sandboxes = mutableListOf<CodeSandbox>()
    private val children = mutableListOf<ChildJvm>()

    fun open(
        timeout: Duration = 5.seconds,
        workSpace: Long = 8 * MEGABYTE,
        runtime: String? = null,
        requireUserNamespace: Boolean = false,
    ): CodeSandbox = CodeSandbox.docker(
        image = DockerTestDaemon.image, timeout = timeout, memory = memory, processes = processes, workSpace = workSpace,
        results = results, runtime = runtime, requireUserNamespace = requireUserNamespace,
    ).also { sandboxes += it }

    /** Runs [program] with the limits of [open] in a JVM of its own; with [stay] that JVM waits after the run until it is killed. */
    fun child(
        program: String,
        timeout: Duration = 5.seconds,
        workSpace: Long = 8 * MEGABYTE,
        stay: Boolean = false,
        options: List<String> = emptyList(),
    ): ChildJvm {
        val place = directory.resolve("child-${children.size}").createDirectories()
        return childJvm(place, program, results, memory, workSpace, timeout, stay, options).also { children += it }
    }

    /** The containers of this bench's runs, stopped ones too, without those of a start check. */
    fun containers(): List<SeenContainer> = marked().filterNot { it.isProbe }

    private fun marked(): List<SeenContainer> {
        val listed = DockerTestDaemon.docker("ps", "--all", "--no-trunc", "--filter", "label=dev.ryvn.kait.code=1", "--format", "{{.ID}}")
        if (listed.exit != 0) fail("The containers cannot be listed: $listed")
        // One that was removed since is an error of its own command alone.
        return listed.stdout.lines().filter { it.isNotBlank() }
            .map { DockerTestDaemon.docker("inspect", "--type", "container", "--format", "{{json .}}", it.trim()) }
            .filter { it.exit == 0 }
            .map { SeenContainer(Json.parseToJsonElement(it.stdout).jsonObject) }
            .filter { it.memory == memory }
    }

    /**
     * The sandbox waits half its answer time for `docker rm` and then leaves the rest to the daemon, so a
     * container may still be on its way out when a run returns. One in that state gets [within] to go; one
     * in any other state, or still there after that, was left behind.
     */
    fun assertNoContainerLeft(after: Any, within: Duration = 30.seconds) {
        val start = TimeSource.Monotonic.markNow()
        var left = containers()
        while (left.isNotEmpty() && left.all { it.removing } && start.elapsedNow() < within) {
            Thread.sleep(100)
            left = containers()
        }
        assertEquals(emptyList(), left.map { it.toString() }, "Containers were left behind after $after")
    }

    fun awaitContainer(within: Duration = 30.seconds, alongside: () -> String = { "" }): SeenContainer =
        eventually("a running container", within, alongside) { containers().firstOrNull { it.running } }

    /** Waits until the program itself runs, so its files have arrived. */
    fun awaitProgram(alongside: () -> String = { "" }): SeenContainer {
        var seen = "no running container"
        return eventually("a container that runs main.py", 30.seconds, { "$seen\n${alongside()}" }) {
            containers().firstOrNull { it.running }?.takeIf { container ->
                val top = DockerTestDaemon.docker("top", container.name)
                seen = top.toString()
                // The wrapper's own command line and that of timeout hold the same words.
                top.stdout.lines().any { it.trimEnd().endsWith("python3 main.py") && "timeout" !in it }
            }
        }
    }

    /** Names of the stored results. */
    fun storedResults(): List<String> =
        if (results.exists()) results.listDirectoryEntries().map { it.name }.filter(RESULT_KEY::matches) else emptyList()

    override fun close() {
        children.forEach { it.kill() }
        if (!DockerTestDaemon.isAvailable) return
        try {
            sandboxes.forEach { it.close() }
        } finally {
            marked().forEach { DockerTestDaemon.docker("rm", "--force", "--volumes", it.name) }
        }
    }

    companion object {
        const val PROCESSES: Int = 16
    }
}

/** Starts [DockerChildJvm] with its program and its log in [place], and with [path] before its PATH. */
internal fun childJvm(
    place: Path,
    program: String,
    results: Path,
    memory: Long,
    workSpace: Long,
    timeout: Duration = 5.seconds,
    stay: Boolean = false,
    options: List<String> = emptyList(),
    path: Path? = null,
): ChildJvm {
    val text = place.resolve("program.py").apply { writeText(program) }
    val output = place.resolve("child.log")
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    val command = listOf(java) + options + listOf("-cp", System.getProperty("java.class.path"), DockerChildJvm::class.java.name) +
        listOf(memory, workSpace, timeout.inWholeSeconds, results, text, if (stay) DockerChildJvm.STAY else "end").map { it.toString() }
    val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile())
    if (path != null) builder.environment()["PATH"] = "$path:${System.getenv("PATH")}"
    return ChildJvm(builder.start(), output)
}

/** A JVM started by [childJvm]. */
internal class ChildJvm(private val process: Process, private val output: Path) {
    val text: String get() = if (output.exists()) output.readText() else ""

    /** The outcome the child printed, once it did. */
    fun awaitOutcome(within: Duration = 60.seconds): String = eventually("the outcome of the child JVM", within, { text }) {
        text.lines().dropLast(1).firstOrNull { it.startsWith(DockerChildJvm.OUTCOME) }
            ?: if (process.isAlive) null else fail("The child JVM ended with exit code ${process.exitValue()} and no outcome:\n$text")
    }

    /** Lines the child printed with [prefix]. */
    fun lines(prefix: String): List<String> = text.lines().filter { it.startsWith(prefix) }

    fun awaitExit(within: Duration = 60.seconds): Int {
        if (!process.waitFor(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)) fail("The child JVM still runs after $within:\n$text")
        return process.exitValue()
    }

    /** SIGKILL to the JVM alone: its docker client lives on, as it would after a crash. */
    fun kill() {
        process.destroyForcibly().waitFor()
    }

    /** SIGKILL to the JVM and then to every docker client it had started, so nothing is attached to the container. */
    fun killWithClients() {
        val clients = process.descendants().toList()
        kill()
        clients.forEach { it.destroyForcibly() }
    }
}

internal fun <T : Any> eventually(what: String, within: Duration, alongside: () -> String = { "" }, find: () -> T?): T {
    val start = TimeSource.Monotonic.markNow()
    while (true) {
        find()?.let { return it }
        if (start.elapsedNow() > within) fail("Waited $within for $what. ${alongside()}")
        Thread.sleep(100)
    }
}

/** Waits until anyone may remove [container]. */
internal fun awaitDeadline(container: SeenContainer) {
    val wait = container.deadline.epochSecond + 2 - Instant.now().epochSecond
    if (wait > 120) fail("The deadline of $container is $wait s away; the time limit and about a minute were expected.")
    if (wait > 0) Thread.sleep(wait * 1_000)
}

/** What every test with a real daemon shares. */
internal abstract class DockerTest {
    @TempDir
    lateinit var directory: Path

    protected open val bench: DockerBench by lazy { DockerBench(directory) }

    @AfterEach
    fun removeWhatTheTestMade() = bench.close()

    /** One line for the reader of the log; docker-tests.sh prints them all at its end. */
    protected fun observed(test: String, what: String) =
        println("D $test: OBSERVED " + what.lines().joinToString(" | ") { it.trim() }.take(1_000))
}
