@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: where [codeTools] runs the programs the model writes. One instance serves any number of agents and
 * runs; [close] it when the application stops.
 */
@ExperimentalKaitApi
public sealed class CodeSandbox : AutoCloseable {
    /**
     * Experimental: the file a run returned under this [CodeFile.id], or null when there is none or its result is no
     * longer kept. Any other text gives null; an id is never read as a path.
     */
    @ExperimentalKaitApi
    public abstract fun file(id: String): Path?

    /** Experimental: kills and removes the containers this instance still runs. Stored results stay until they are too old. */
    @ExperimentalKaitApi
    abstract override fun close()

    /** Opens sandboxes for [codeTools]. */
    public companion object {
        /**
         * Experimental: a sandbox that runs each program in a new Linux container, through the `docker` command of this
         * machine. A container has no network, no file of this machine, no variable of this process's environment and an
         * image it cannot change.
         *
         * This call asks the daemon for its conditions, checks the image and starts one container, so it blocks for some
         * seconds. It never pulls: [image] must be there already. The default image has only Python's standard library.
         *
         * Each program gets at most [timeout], [memory] bytes with no swap on top, [cpus] processors, [processes]
         * processes and threads, and [workSpace] bytes, held in memory, for its input, its output and its files together.
         * At most [maxConcurrent] run at once. A finished run's result is kept in the directory [results] for
         * [keepResults], and the same program on the same files gets it again without running.
         *
         * [runtime] names another container runtime the daemon has, such as `runsc`. The kernel is shared with this machine
         * otherwise; [requireUserNamespace] refuses a daemon that runs containers without a user namespace.
         *
         * Throws [KaitConfigurationException] and starts nothing: KAIT-E240 when the daemon cannot be asked, E241 when it
         * lacks a condition, E242 when the image is absent or lacks a command, E243 when a created container is not what was
         * asked, E244 when [results] cannot be used, and E216 when [timeout] is not 1 second to 1 hour, [memory] not 32 MB to
         * 64 GB, [cpus] not 0.1 to 64, [processes] not 8 to 4,096, [workSpace] not 1 MB to 4 GB, [maxConcurrent] not 1 to 64,
         * [keepResults] not 1 minute to 30 days, or [image] or [runtime] is not a name.
         */
        @ExperimentalKaitApi
        public fun docker(
            image: String = "python:3.13-slim",
            timeout: Duration = 30.seconds,
            memory: Long = 512L * 1024 * 1024,
            cpus: Double = 1.0,
            processes: Int = 64,
            workSpace: Long = 64L * 1024 * 1024,
            maxConcurrent: Int = 2,
            results: Path = Path.of(System.getProperty("java.io.tmpdir"), "kait-code"),
            keepResults: Duration = 1.hours,
            runtime: String? = null,
            requireUserNamespace: Boolean = false,
        ): CodeSandbox = dockerWith(
            DockerSettings(
                image, timeout, memory, cpus, processes, workSpace, maxConcurrent, results, keepResults, runtime, requireUserNamespace,
            ),
        )
    }
}

/**
 * Experimental: a file a program wrote to `/work/out`. Its bytes and its name come from the program: treat both as data
 * from a stranger.
 */
@ExperimentalKaitApi
public class CodeFile internal constructor(
    /** The file's name, reduced to letters, digits, `.`, `_` and `-`. */
    public val name: String,
    /** The media type the first bytes show, or `application/octet-stream`; never taken from [name]. */
    public val mediaType: String,
    /** The size in bytes. */
    public val size: Long,
    /** The SHA-256 of the bytes, as 64 lowercase hexadecimal digits. */
    public val sha256: String,
    /** The handle [CodeSandbox.file] takes: the same program on the same files gives the same id. */
    public val id: String,
    /** Where the bytes are while the result is kept; copy them to keep them longer. */
    public val path: Path,
) {
    override fun equals(other: Any?): Boolean =
        other is CodeFile && name == other.name && mediaType == other.mediaType && size == other.size &&
            sha256 == other.sha256 && id == other.id && path == other.path

    override fun hashCode(): Int = listOf(name, mediaType, size, sha256, id, path).hashCode()

    override fun toString(): String = "CodeFile(name=$name, mediaType=$mediaType, size=$size, sha256=$sha256, id=$id)"
}
