@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ManagedTool
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

internal const val IMAGE_ID = "sha256:4f1c0c6b1d2e3a4958677685940312233445566778899aabbccddeeff0011223"

/** An answer of docker recorded under test/resources/docker. */
internal fun recorded(name: String): JsonObject =
    Json.parseToJsonElement(checkNotNull(FakeDocker::class.java.getResource("/docker/$name.json")).readText()).jsonObject

/** A copy with the value at the dotted [path] replaced; null removes it. */
internal fun JsonObject.with(path: String, value: JsonElement?): JsonObject {
    val key = path.substringBefore('.')
    val rest = path.substringAfter('.', "")
    val changed = if (rest.isEmpty()) value else getValue(key).jsonObject.with(rest, value)
    return JsonObject(if (changed == null) this - key else this + (key to changed))
}

internal class TestClock(private var now: Instant = Instant.ofEpochSecond(1_800_000_000)) : Clock() {
    fun advance(by: Duration) {
        now += by.toJavaDuration()
    }

    override fun instant(): Instant = now
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
}

/** The defaults of `CodeSandbox.docker`, which `keepResultsDefaultsToOneHour` compares with the public ones. */
internal fun settings(
    results: Path,
    image: String = "python:3.13-slim",
    timeout: Duration = 30.seconds,
    memory: Long = 512L * 1024 * 1024,
    cpus: Double = 1.0,
    processes: Int = 64,
    workSpace: Long = 64L * 1024 * 1024,
    maxConcurrent: Int = 2,
    keepResults: Duration = 1.hours,
    runtime: String? = null,
    requireUserNamespace: Boolean = false,
) = DockerSettings(
    image, timeout, memory, cpus, processes, workSpace, maxConcurrent, results, keepResults, runtime, requireUserNamespace,
)

/** A fake docker with a daemon that has every condition, a results directory and a clock. */
internal class CodeFixture(directory: Path) {
    val docker = FakeDocker(directory.resolve("fake"))
    val results: Path = directory.resolve("results")
    val clock = TestClock()

    /** Prepares every answer of a start that succeeds and of runs whose program prints [stdout]. */
    fun ready(settings: DockerSettings = settings(results), stdout: String = "done\n") {
        docker.answer("version", recorded("version").toString())
        docker.answer("info", recorded("info").with("Runtimes.${settings.runtime ?: "runc"}", buildJsonObject { put("path", "x") }).toString())
        docker.answer("image-inspect", recorded("image").toString())
        docker.answer("ps")
        docker.answer("create", "9a8b7c6d5e4f3a2b1c0d9e8f7a6b5c4d3e2f1a0b9c8d7e6f5a4b3c2d1e0f9a8b\n")
        docker.answer("inspect", container(settings).toString())
        docker.answer("inspect-state", recorded("state").toString())
        docker.answer("kill")
        docker.answer("rm")
        docker.answerOnce("start", "ready\n")
        docker.answer("start", output(stdout))
    }

    /** What docker inspect says of a container created as [settings] ask. */
    fun container(settings: DockerSettings = settings(results)): JsonObject = recorded("container")
        .with("HostConfig.Memory", JsonPrimitive(settings.memory))
        .with("HostConfig.MemorySwap", JsonPrimitive(settings.memory))
        .with("HostConfig.PidsLimit", JsonPrimitive(settings.processes))
        .with("HostConfig.NanoCpus", JsonPrimitive((settings.cpus * 1_000_000_000).toLong()))
        .with("HostConfig.Runtime", JsonPrimitive(settings.runtime ?: "runc"))
        .with(
            "HostConfig.Tmpfs",
            buildJsonObject {
                put("/tmp", "rw,noexec,nosuid,nodev,size=16m")
                put("/work", "rw,noexec,nosuid,nodev,size=${settings.workSpace},uid=65534,gid=65534,mode=0700")
            },
        )

    fun open(settings: DockerSettings = settings(results), cli: DockerCli = cli()): CodeSandbox = dockerWith(settings, cli, clock)

    fun cli(answerWithin: Duration = 10.seconds, grace: Duration = 5.seconds): DockerCli =
        DockerCli(listOf(docker.executable.toString()), answerWithin, grace)

    /** A sandbox whose start check passed, with the calls of that start forgotten. */
    fun started(settings: DockerSettings = settings(results), stdout: String = "done\n", cli: DockerCli = cli()): CodeSandbox {
        ready(settings, stdout)
        return open(settings, cli).also { docker.forget() }
    }

    /** The keys of the results in place. */
    fun storedKeys(): List<String> =
        if (results.exists()) results.listDirectoryEntries().filter { it.isDirectory() && RESULT_KEY.matches(it.name) }.map { it.name } else emptyList()
}

internal val RESULT_KEY = Regex("[0-9a-f]{64}")

/** The kit's tool as an adapter calls it: a failed call throws what the agent would turn into an error result. */
internal class Kit<C>(private val context: C, register: ToolsBuilder<C>.() -> Unit) {
    val tool: ManagedTool<C> = ToolsBuilder<C>().apply(register).buildManaged().single()

    suspend fun run(program: String): String = tool.call(buildJsonObject { put("code", program) }, context)
}

internal fun CodeSandbox.kit(files: List<Path> = emptyList(), onFile: (suspend (Unit, CodeFile) -> Unit)? = null): Kit<Unit> =
    Kit(Unit) { codeTools(this@kit, onFile = onFile) { files } }
