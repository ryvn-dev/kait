package dev.ryvn.kait.tools.code

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val MAX_ANSWER_BYTES = 16 * 1024 * 1024
private const val MAX_ERROR_BYTES = 64 * 1024

/** The docker command could not be started, did not answer in time, failed, or answered something unreadable. */
internal class DockerFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/** What a finished docker command printed. */
internal class Answer(val exit: Int, val stdout: String, val stderr: String)

/** How the output of a started container ended. */
internal enum class OutputEnd { Ended, OverLimit }

/** A started container's docker process. [destroy] ends that process alone, never the container. */
internal class Attached(private val process: Process, val end: Deferred<OutputEnd>, private val errors: FutureTask<String>) {
    fun destroy() {
        process.destroyForcibly()
    }

    /** What docker itself said, once the process has ended. */
    fun stderr(): String = errors.within(1.seconds).orEmpty()
}

/**
 * The docker command, how long it may take to answer a question, and how much longer than its time limit a run may take
 * before its container is killed from outside.
 */
internal class DockerCli(
    val command: List<String> = listOf("docker"),
    val answerWithin: Duration = 10.seconds,
    val grace: Duration = 5.seconds,
) {
    /** Runs one docker command to its end and returns what it said, whatever its exit code. */
    fun ask(arguments: List<String>, within: Duration = answerWithin): Answer {
        val process = start(arguments)
        try {
            quietly { process.outputStream.close() }
            val stdout = reader(process.inputStream, MAX_ANSWER_BYTES)
            val stderr = reader(process.errorStream, MAX_ERROR_BYTES)
            if (!process.waitFor(within.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                throw DockerFailure("${described(arguments)} did not answer within $within")
            }
            val answer = stdout.within(1.seconds) ?: throw DockerFailure("${described(arguments)} did not end its answer")
            return Answer(process.exitValue(), answer, stderr.within(1.seconds).orEmpty())
        } finally {
            process.destroyForcibly()
        }
    }

    /** The JSON object one docker command prints. */
    fun askJson(vararg arguments: String): JsonObject = json(arguments.asList(), ask(arguments.asList()))

    fun json(arguments: List<String>, answer: Answer): JsonObject {
        if (answer.exit != 0) throw failed(arguments, answer)
        return try {
            Json.parseToJsonElement(answer.stdout) as? JsonObject
        } catch (_: SerializationException) {
            null
        } ?: throw DockerFailure("${described(arguments)} answered something that is not a JSON object")
    }

    fun failed(arguments: List<String>, answer: Answer): DockerFailure =
        DockerFailure("${described(arguments)} failed with exit code ${answer.exit}: ${answer.stderr.oneLine()}")

    /**
     * Starts the container [name], writes [input] to it and collects its output in the file [output], at most [maxBytes]
     * of it. A failure of [input] ends [Attached.end] with that failure.
     */
    fun attach(name: String, output: Path, maxBytes: Long, input: (OutputStream) -> Unit): Attached {
        val process = start(listOf("start", "--attach", "--interactive", name))
        val end = CompletableDeferred<OutputEnd>()
        val errors = reader(process.errorStream, MAX_ERROR_BYTES)
        background {
            val stdin = process.outputStream
            try {
                input(stdin)
            } catch (_: IOException) {
                // The container stopped reading; its output says how it ended.
            } catch (e: Exception) {
                end.completeExceptionally(e)
            } finally {
                quietly { stdin.close() }
            }
        }
        background {
            try {
                val whole = Files.newOutputStream(output).use { file -> process.inputStream.copyAtMost(maxBytes, file) }
                if (whole) process.waitFor()
                end.complete(if (whole) OutputEnd.Ended else OutputEnd.OverLimit)
            } catch (e: Exception) {
                end.completeExceptionally(e)
            }
        }
        return Attached(process, end, errors)
    }

    private fun start(arguments: List<String>): Process = try {
        ProcessBuilder(command + arguments).start()
    } catch (e: IOException) {
        throw DockerFailure("The command '${command.first()}' could not be started for ${described(arguments)}", e)
    }

    private fun described(arguments: List<String>): String =
        "docker " + arguments.take(if (arguments.first() == "image") 2 else 1).joinToString(" ")
}

/** Copies to the end and returns true, or stops after [limit] bytes and returns false. */
private fun InputStream.copyAtMost(limit: Long, target: OutputStream): Boolean {
    val buffer = ByteArray(64 * 1024)
    var left = limit
    while (true) {
        val read = read(buffer, 0, minOf(buffer.size.toLong(), left + 1).toInt())
        if (read < 0) return true
        if (read > left) return false
        target.write(buffer, 0, read)
        left -= read
    }
}

/** The first [limit] bytes of the stream as text; the rest is read and dropped, so that its writer never waits. */
private fun reader(stream: InputStream, limit: Int): FutureTask<String> {
    val task = FutureTask {
        val kept = stream.readNBytes(limit)
        quietly { stream.copyTo(OutputStream.nullOutputStream()) }
        kept.decodeToString()
    }
    background(task::run)
    return task
}

private fun <T> FutureTask<T>.within(limit: Duration): T? = try {
    get(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
} catch (_: TimeoutException) {
    null
} catch (_: ExecutionException) {
    null
}

private fun background(work: () -> Unit) {
    thread(isDaemon = true, name = "kait-tools-code docker") { work() }
}

private inline fun quietly(work: () -> Unit) {
    try {
        work()
    } catch (_: IOException) {
        // The other side has gone, which its exit code reports.
    }
}

internal fun String.oneLine(): String = trim().replace(Regex("\\s+"), " ").take(400)
