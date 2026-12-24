@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.code

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Experimental: where [codeTools] runs the programs the model writes, opened with [docker]. One instance serves any number of
 * agents and runs; [close] it when the application stops.
 */
@ExperimentalKaitApi
public sealed class CodeSandbox : AutoCloseable {
    /**
     * Experimental: the file a run returned under this [CodeFile.id], or null when there is none or its result is no
     * longer kept. Any other text gives null; an id is never read as a path.
     */
    @ExperimentalKaitApi
    public abstract fun file(id: String): Path?

    /**
     * Experimental: asks Docker to kill and remove the containers this instance still runs, and runs nothing more: a later
     * call reads that the sandbox is not available. Stored results stay until they are too old.
     */
    @ExperimentalKaitApi
    abstract override fun close()

    /** The limits a tool description states. */
    internal abstract val settings: DockerSettings

    /** The result of [program] on [files], stored or new; [RunFailure] when there is none. */
    internal abstract suspend fun run(program: String, files: List<Path>): FinishedRun

    /** Opens sandboxes for [codeTools]. */
    public companion object {
        /**
         * Experimental: a sandbox that runs each program in a new Linux container, through the `docker` command of this
         * machine.
         *
         * **Scope.** Every container is asked for with no network, no directory of this machine, no variable of this process's
         * environment, a read-only [image], no capability, and a user that is not root. Before it starts, Kait compares what
         * `docker inspect` says of it with what was asked. What Docker and the kernel then do is theirs: the kernel is shared
         * with this machine, and a fault in it, in the runtime or in the daemon can let a program out. [runtime] names another
         * runtime the daemon has, such as `runsc`; [requireUserNamespace] refuses a daemon that reports neither rootless mode
         * nor a user namespace. What is in the image is yours to know: a program can read all of it.
         *
         * **Refused.** A daemon that lacks a condition, an image that is not on this machine or lacks a command, a container that
         * `docker create` warned about, and one that differs from what was asked. Nothing is run with less, and no image is
         * ever pulled. The default image has only Python's standard library.
         *
         * **Limits.** Each program gets at most [timeout], [memory] bytes with no swap on top, [cpus] processors (to three
         * decimal places), [processes] processes and threads, and [workSpace] bytes, held in memory, for its input, what it
         * prints and its files together. Those bytes count against [memory] too, so a [workSpace] larger than [memory] cannot be
         * filled. A program can write to the work directory (`--tmpfs /work`, [workSpace] bytes), to `/tmp` (`--tmpfs /tmp`,
         * 16 MB) and to device nodes that keep nothing, such as `/dev/null`; message queues in `/dev/mqueue` get no bytes
         * (`--ulimit msgqueue=0:0`), and the image is read-only. A container still there 5 seconds after the time limit is killed from outside. At
         * most [maxConcurrent] run at once in this instance. A result is kept in the directory [results] for [keepResults],
         * and the same program on the same files gets it again without running. Kait makes that directory for its owner alone.
         * Containers and unfinished results of a process that died are removed by the next start or run on the same daemon
         * and directory, once their deadline has passed.
         *
         * **Errors.** This call asks the daemon, checks the image and starts one container, so it blocks for some seconds. It
         * throws [KaitConfigurationException] and gives no sandbox: KAIT-E240 when the daemon cannot be asked, E241 when it
         * lacks a condition, E242 when the image is absent or lacks a command, E243 when a container is not what was asked,
         * E244 when [results] cannot be written, belongs to another user or can be written by one, and E216 when [timeout] is
         * not 1 second to 1 hour, [memory] not 32 MB to 64 GB, [cpus] not 0.1 to 64, [processes] not 8 to 4,096, [workSpace] not
         * 1 MB to 4 GB, [maxConcurrent] not 1 to 64, [keepResults] not 1 minute to 30 days, or [image] or [runtime] is not a name.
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

/** A stored run and its files as the application gets them. */
internal class FinishedRun(val run: StoredRun, val files: List<CodeFile>)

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
