@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.IOException
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val MB = 1024L * 1024
private const val GB = 1024L * MB
private val IMAGE = Regex("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,511}")
private val IMAGE_ID = Regex("sha256:[0-9a-f]{64}")
private val RUNTIME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
private val DEADLINE_ALLOWANCE = 60.seconds
private val SWEEP_EVERY = 1.minutes

/** What `CodeSandbox.docker` was called with; a value out of its range is KAIT-E216. */
internal class DockerSettings(
    val image: String,
    val timeout: Duration,
    val memory: Long,
    val cpus: Double,
    val processes: Int,
    val workSpace: Long,
    val maxConcurrent: Int,
    val results: Path,
    val keepResults: Duration,
    val runtime: String?,
    val requireUserNamespace: Boolean,
) {
    init {
        require(IMAGE.matches(image)) { "image must be the name or id of an image, but was '$image'" }
        require(timeout in 1.seconds..1.hours) { "timeout must be 1 second to 1 hour, but was $timeout" }
        require(memory in 32 * MB..64 * GB) { "memory must be 32 MB to 64 GB, but was $memory bytes" }
        require(cpus in 0.1..64.0) { "cpus must be 0.1 to 64, but was $cpus" }
        require(processes in 8..4_096) { "processes must be 8 to 4,096, but was $processes" }
        require(workSpace in MB..4 * GB) { "workSpace must be 1 MB to 4 GB, but was $workSpace bytes" }
        require(maxConcurrent in 1..64) { "maxConcurrent must be 1 to 64, but was $maxConcurrent" }
        require(keepResults in 1.minutes..30.days) { "keepResults must be 1 minute to 30 days, but was $keepResults" }
        require(runtime == null || RUNTIME.matches(runtime)) { "runtime must be the name of a runtime, but was '$runtime'" }
    }

    /** [cpus] to three places: docker refuses a number with more than nine. */
    val cpuLimit: BigDecimal = BigDecimal(cpus).setScale(3, RoundingMode.HALF_UP).stripTrailingZeros()

    /** [timeout] in whole seconds, rounded up: not every `timeout` command takes a fraction. */
    val wholeSeconds: Long = (timeout.inWholeMilliseconds + 999) / 1_000

    private inline fun require(valid: Boolean, problem: () -> String) {
        if (!valid) throw KaitConfigurationException("KAIT-E216", "CodeSandbox.docker: ${problem()}. No sandbox was started.")
    }
}

/** `CodeSandbox.docker` over another docker command and [clock], which dates deadlines and results. */
internal fun dockerWith(
    settings: DockerSettings,
    docker: DockerCli = DockerCli(),
    clock: Clock = Clock.systemUTC(),
): CodeSandbox {
    val imageId = try {
        docker.requireDaemon(settings)
        docker.imageId(settings.image)
    } catch (e: DockerFailure) {
        throw noDaemon(e)
    }
    val sandbox = DockerSandbox(settings, docker, clock, imageId, ResultStore.open(settings.results, settings.keepResults, clock))
    try {
        sandbox.check()
    } catch (e: DockerFailure) {
        throw noDaemon(e)
    }
    return sandbox
}

private fun noDaemon(cause: DockerFailure) = KaitConfigurationException(
    "KAIT-E240",
    "${cause.message}, so no sandbox was started. Install Docker, start its daemon, and check that `docker version` and " +
        "`docker info` answer for the user of this process.",
    cause,
)

private fun lacks(condition: String, fix: String) =
    KaitConfigurationException("KAIT-E241", "The Docker daemon $condition, so no sandbox was started. $fix")

private fun JsonObject.text(path: String): String? = (at(path) as? JsonPrimitive)?.contentOrNull

/** Asks for what the daemon would otherwise drop with a warning, or not have. */
private fun DockerCli.requireDaemon(settings: DockerSettings) {
    val version = askJson("version", "--format", "{{json .}}")
    if (version.at("Server") !is JsonObject) throw DockerFailure("docker version answered without a server")
    val info = askJson("info", "--format", "{{json .}}")
    val problems = (info.at("ServerErrors") as? JsonArray).orEmpty()
    if (problems.isNotEmpty()) throw DockerFailure("docker info reported ${problems.joinToString().oneLine()}")
    val system = info.text("OSType") ?: throw DockerFailure("docker info answered without an OSType")
    if (system != "linux") throw lacks("runs $system containers and not Linux ones", "Use a daemon that runs Linux containers.")

    val security = (info.at("SecurityOptions") as? JsonArray).orEmpty()
        .map { (it as? JsonPrimitive)?.contentOrNull.orEmpty().substringBefore(',') }
    if ("name=seccomp" !in security) throw lacks("reports no seccomp", "Use a kernel and a daemon built with seccomp.")
    if (info.text("CgroupDriver") in setOf(null, "", "none")) {
        throw lacks("has no cgroup driver, so it would drop every limit", "Give the daemon cgroups; a rootless one needs systemd and cgroup v2.")
    }
    listOf("MemoryLimit", "SwapLimit", "PidsLimit", "CpuCfsQuota").firstOrNull { info.text(it) != "true" }?.let { limit ->
        throw lacks("reports no $limit, so it would drop that limit", "Turn the cgroup controller on in the kernel, or use another machine.")
    }
    val runtimes = (info.at("Runtimes") as? JsonObject)?.keys.orEmpty()
    if (settings.runtime != null && settings.runtime !in runtimes) {
        throw lacks("has no runtime named ${settings.runtime}", "Register it with the daemon, or leave runtime out.")
    }
    if (settings.requireUserNamespace && security.none { it == "name=rootless" || it == "name=userns" }) {
        throw lacks(
            "runs containers without a user namespace, and requireUserNamespace is set",
            "Run the daemon rootless or with userns-remap, or leave requireUserNamespace out.",
        )
    }
}

/** The id of the content [image] names now. Every container is created from that id, never from the name. */
private fun DockerCli.imageId(image: String): String {
    val question = listOf("image", "inspect", "--format", "{{json .}}", image)
    val answer = ask(question)
    if (answer.exit != 0 && "no such image" in answer.stderr.lowercase()) {
        throw KaitConfigurationException(
            "KAIT-E242",
            "The image $image is not on this machine, so no sandbox was started. Run `docker pull $image`, or build it; Kait " +
                "never pulls an image.",
        )
    }
    return json(question, answer).text("Id")?.takeIf(IMAGE_ID::matches)
        ?: throw DockerFailure("docker image inspect answered without an image id")
}

internal class DockerSandbox(
    override val settings: DockerSettings,
    private val docker: DockerCli,
    private val clock: Clock,
    private val imageId: String,
    private val store: ResultStore,
) : CodeSandbox() {
    private val places = Semaphore(settings.maxConcurrent)
    private val running: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var sweptAt = clock.instant()

    /** More than a full work directory takes as a tar: half a kilobyte of header for each four of content, and 1 MB. */
    private val maxOutputBytes = settings.workSpace + settings.workSpace / 8 + MB

    @Volatile
    private var closed = false

    override fun file(id: String): Path? = store.file(id)

    override fun close() {
        closed = true
        running.toList().forEach { name ->
            kill(name)
            remove(name)
        }
    }

    override fun toString(): String = "CodeSandbox(docker, image=${settings.image})"

    /** Removes leftovers, then lets one container show that the image has what a run needs. */
    fun check() {
        sweep(failing = true)
        val name = newName()
        val answer = try {
            create(name, "probe", listOf(PROBE))
            docker.ask(listOf("start", "--attach", "--interactive", name), within = docker.answerWithin * 3)
        } finally {
            remove(name)
        }
        val said = answer.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (said == listOf(READY)) return
        val missing = said.filter { it in NEEDED_COMMANDS }.ifEmpty { if ("/bin/sh" in answer.stderr) listOf("/bin/sh") else emptyList() }
        if (missing.isEmpty()) throw docker.failed(listOf("start"), answer)
        throw KaitConfigurationException(
            "KAIT-E242",
            "The image ${settings.image} has no ${missing.joinToString()}, so no sandbox was started. A program needs sh, " +
                "${NEEDED_COMMANDS.joinToString()} in it: add them, or use an image such as python:3.13-slim.",
        )
    }

    override suspend fun run(program: String, files: List<Path>): FinishedRun = withContext(Dispatchers.IO) {
        val input = ProgramInput.of(program, files, settings.workSpace)
        val key = input.key(imageId, settings)
        val run = store.find(key) ?: inPlace { store.find(key) ?: execute(key, input) }
        FinishedRun(run, run.files.map { CodeFile(it.name, it.mediaType, it.size, it.sha256, "$key/${it.name}", store.path(key, it)) })
    }

    private suspend fun <T> inPlace(block: suspend () -> T): T {
        var held = false
        try {
            withTimeoutOrNull(settings.timeout) {
                places.acquire()
                held = true
            }
            if (!held) throw RunFailure(Texts.busy(settings.timeout))
            return block()
        } finally {
            if (held) places.release()
        }
    }

    private suspend fun execute(key: String, input: ProgramInput): StoredRun {
        val unfinished = try {
            requireOpen()
            sweep(failing = false)
            store.begin(deadline())
        } catch (e: IOException) {
            throw RunFailure(Texts.NOT_AVAILABLE, e)
        }
        try {
            val output = unfinished.resolve("output.tar")
            val ending = contain(key, input, output)
            return store.put(key, unfinished, stored(ending, output, unfinished))
        } catch (e: DockerFailure) {
            throw RunFailure(Texts.NOT_AVAILABLE, e)
        } catch (e: IOException) {
            throw RunFailure(Texts.NOT_AVAILABLE, e)
        } finally {
            store.delete(unfinished)
        }
    }

    /** How a container ended. [elapsed] is null when it was killed from outside at its time limit, and nothing came back. */
    private class Ending(val elapsed: Duration?, val outOfMemory: Boolean)

    /** One container from its creation to its removal, which nothing skips: not a failure, not a cancellation. */
    private suspend fun contain(key: String, input: ProgramInput, output: Path): Ending {
        val name = newName()
        var attached: Attached? = null
        var ended = false
        running += name
        try {
            create(name, key, listOf(WRAPPER, "kait-code", settings.wholeSeconds.toString()))
            currentCoroutineContext().ensureActive()
            requireOpen()
            val started = TimeSource.Monotonic.markNow()
            attached = docker.attach(name, output, maxOutputBytes, input::writeTo)
            val end = withTimeoutOrNull(settings.timeout + docker.grace) { attached.end.await() }
            val elapsed = started.elapsedNow()
            requireOpen()
            if (end == null) return Ending(elapsed = null, outOfMemory = false)
            if (end == OutputEnd.OverLimit) throw RunFailure(Texts.outputTooLarge(settings.workSpace))
            val state = docker.askJson("inspect", "--type", "container", "--format", "{{json .State}}", name)
            if (state.text("Status") != "exited") {
                throw DockerFailure("docker start ended, but its container is '${state.text("Status")}': ${attached.stderr().oneLine()}")
            }
            ended = true
            return Ending(elapsed, state.text("OOMKilled") == "true")
        } finally {
            withContext(NonCancellable) {
                if (attached != null && !ended) kill(name)
                remove(name)
                attached?.destroy()
                running -= name
            }
        }
    }

    private fun stored(ending: Ending, output: Path, unfinished: Path): StoredRun {
        if (ending.elapsed == null) {
            Files.deleteIfExists(output)
            return StoredRun(null, timedOut = true, outOfMemory = false, "", "", 0, emptyList())
        }
        val returned = Files.newInputStream(output).use { readOutputTar(it, store.filesOf(unfinished), maxOutputBytes) }
        Files.delete(output)
        val outOfMemory = ending.outOfMemory && returned.exitCode != 0
        if (!outOfMemory && (returned.exitCode == null || !returned.complete)) throw RunFailure(Texts.WITHOUT_RESULT)
        val timedOut = !outOfMemory && returned.exitCode in KILLED_BY_TIMEOUT && ending.elapsed >= settings.timeout
        return StoredRun(
            returned.exitCode, timedOut, outOfMemory, returned.stdout, returned.stderr, returned.leftOut,
            returned.files.map { StoredFile(it.name, it.path.fileName.toString(), mediaType(it.path), it.size, it.sha256) },
            returned.full, returned.printedBytes, returned.leftOutBytes,
        )
    }

    /** Creates a container and compares it with what was asked before anything is sent to it. */
    private fun create(name: String, key: String, script: List<String>) {
        val arguments = settings.createArguments(name, key, deadline(), imageId, script)
        val answer = docker.ask(arguments)
        if (answer.exit != 0) throw docker.failed(arguments, answer)
        if (answer.stderr.isNotBlank()) throw notAsAsked("docker create warned: ${answer.stderr.oneLine()}")
        val container = docker.askJson("inspect", "--type", "container", "--format", "{{json .}}", name)
        settings.differenceIn(container, imageId)?.let { throw notAsAsked("$it differs") }
    }

    private fun kill(name: String) = tryTo("kill", name)

    /** A container that is gone, or that someone else is removing, is as good as removed; any other one stays for a sweep. */
    private fun remove(name: String) = tryTo("rm", "--force", "--volumes", name)

    private fun tryTo(vararg arguments: String) {
        try {
            docker.ask(arguments.asList(), within = docker.answerWithin / 2)
        } catch (_: DockerFailure) {
        }
    }

    private fun sweep(failing: Boolean) {
        synchronized(running) {
            val now = clock.instant()
            if (!failing && now < sweptAt.plusMillis(SWEEP_EVERY.inWholeMilliseconds)) return
            sweptAt = now
        }
        store.sweep()
        val question = listOf("ps", "--all", "--no-trunc", "--filter", "label=$LABEL=1", "--format", "{{.ID}}\t{{.Label \"$DEADLINE_LABEL\"}}")
        try {
            val answer = docker.ask(question)
            if (answer.exit != 0) throw docker.failed(question, answer)
            answer.stdout.lines().map { it.split('\t') }
                .filter { it.size == 2 && (it[1].trim().toLongOrNull() ?: Long.MAX_VALUE) < clock.instant().epochSecond }
                .forEach { remove(it[0]) }
        } catch (e: DockerFailure) {
            if (failing) throw e
        }
    }

    private fun deadline(): Long = clock.instant().epochSecond + settings.wholeSeconds + (docker.grace + DEADLINE_ALLOWANCE).inWholeSeconds

    private fun requireOpen() {
        if (closed) throw RunFailure(Texts.NOT_AVAILABLE, IllegalStateException("The sandbox was closed."))
    }

    private fun newName() = "kait-code-${randomHex(12)}"

    private companion object {
        /** What a shell gets from `timeout -s KILL`: the signal's code, or the command's own. */
        val KILLED_BY_TIMEOUT = setOf(124, 137)
    }
}

private val MEDIA_TYPES = listOf(
    byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10) to "image/png",
    byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) to "image/jpeg",
    "GIF87a".toByteArray() to "image/gif",
    "GIF89a".toByteArray() to "image/gif",
    "%PDF-".toByteArray() to "application/pdf",
    byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4) to "application/zip",
)

private fun mediaType(file: Path): String {
    val start = Files.newInputStream(file).use { it.readNBytes(8) }
    return MEDIA_TYPES.firstOrNull { (bytes, _) -> start.size >= bytes.size && start.copyOf(bytes.size).contentEquals(bytes) }?.second
        ?: "application/octet-stream"
}
